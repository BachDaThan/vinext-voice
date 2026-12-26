package com.vinext.voice.ota

import android.content.Context
import com.vinext.voice.EngineCatalog
import com.vinext.voice.NativeVoiceCore
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Data-Only OTA: refreshes voices and dictionary entries without shipping an
 * APK. It never touches code — see [OtaManifest] for the closed file set — and
 * it never fails open:
 *
 *  1. at most one check per 6 hours, or immediately when the user presses
 *     "Kiểm tra cập nhật gói giọng";
 *  2. the manifest is fetched from the pinned https host, parsed by
 *     [OtaManifest.parse] and the payload is fetched into a staging directory;
 *  3. every file is checked for size, SHA-256, magic bytes and its own schema
 *     (registry: engines/licenses/defaults; pack: id + SAFE_DSP_LIMITS seeds;
 *     dictionary: SLH-DSA certificate through the native ViNext core);
 *  4. only then does [install] swap `staging` into `current` with a rename —
 *     the previous generation stays until the swap succeeds, so a kill in the
 *     middle of an update leaves the phone with the earlier data, not with half
 *     of both;
 *  5. any failure deletes the staging directory and leaves the bundled
 *     the bundled voices in charge ([rollback]), which is also what happens with
 *     no network at all.
 *
 * The class is a plain object with injected I/O and clock, because the honest
 * way to test a rollback is to hand it a corrupt download on a JVM.
 */
class OtaContentUpdater(
    private val root: File,
    private val fetch: (String) -> ByteArray?,
    private val verify: (payload: ByteArray, cert: ByteArray, key: ByteArray) -> NativeVoiceCore.PatchVerdict,
    private val bundled: (String) -> ByteArray? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    private val allowedEngines: Collection<String> = EngineCatalog.ENGINES,
    /** Base64 decoder; `android.util.Base64` on device, `java.util.Base64` in tests. */
    private val decode64: (String) -> ByteArray? = ::androidBase64,
) {

    /** What the UI shows and what the next call decides from. */
    enum class Outcome {
        /** Data is in place (fresh download, or already up to date). */
        UPDATED,

        /** Tried inside the 6 h window; nothing was fetched. */
        SKIPPED,

        /** No network, host down, or a truncated body: bundled data still serves. */
        OFFLINE,

        /** Download or verification failed: staging deleted, previous data kept. */
        REJECTED,
    }

    class Result(val outcome: Outcome, val message: String, val files: Int = 0) {
        val ok: Boolean get() = outcome == Outcome.UPDATED || outcome == Outcome.SKIPPED
    }

    /** `filesDir/ota_voices`: `current/` is live, `staging/` is scratch. */
    private val base = File(root, "ota_voices")
    private val current = File(base, "current")
    private val staging = File(base, "staging")
    private val stamp = File(base, "last_check")

    private val last = AtomicReference<Result?>(null)

    /** The last outcome of this process; null before the first check. */
    fun lastResult(): Result? = last.get()

    /** Directory that currently serves the registry: OTA data or the assets. */
    fun registryFile(): File = fileOrCurrent("registry.json", "voices/registry.json")

    /** A pack's file on disk, from the OTA generation when it is active. */
    fun packFile(name: String): File = fileOrCurrent("packs/$name", "voices/packs/$name")

    /** True when an OTA generation is installed and readable. */
    fun installed(): Boolean = File(current, "registry.json").isFile

    /**
     * Check for updates. [force] skips the 6 h window (the Settings button).
     * Never throws: a bad update is a [Outcome.REJECTED], not a crash, because
     * this runs on a phone whose owner is probably reading a book.
     */
    fun update(force: Boolean = false, now: Long = clock()): Result {
        if (!force && now - lastCheckAt() < WINDOW_MS) {
            return Result(Outcome.SKIPPED, "Đã kiểm tra trong 6 giờ qua").also(last::set)
        }
        writeStamp(now)
        val result = try {
            run()
        } catch (t: Throwable) {
            rollback()
            Result(Outcome.REJECTED, "Cập nhật lỗi: ${t.message}")
        }
        last.set(result)
        return result
    }

    private fun run(): Result {
        val manifestBytes = fetch(MANIFEST_URL)
            ?: return Result(Outcome.OFFLINE, "Không có mạng hoặc máy chủ không trả lời")
        val manifest = OtaManifest.parse(manifestBytes.decodeToString())

        // Same data as the active generation? Then there is nothing to install.
        if (manifest.files.all { matches(activeFile(it.path) ?: return@all false, it) }) {
            return Result(Outcome.UPDATED, "Gói giọng đã là mới nhất", manifest.files.size)
        }

        staging.deleteRecursively()
        if (!staging.mkdirs()) throw OtaManifest.Rejected("cannot create $staging")
        for (file in manifest.files) {
            val data = fetch(fileUrl(file.path))
                ?: return fail("Không tải được ${file.path}")
            check(file, data)
            val target = File(staging, file.path.removePrefix("voices/"))
            target.parentFile?.mkdirs()
            target.writeBytes(data)
        }
        // One last look at the staged generation as a whole, then swap.
        OtaManifest.validateRegistry(read(File(staging, "registry.json")), allowedEngines)
        install()
        return Result(Outcome.UPDATED, "Đã cập nhật ${manifest.files.size} tệp giọng", manifest.files.size)
    }

    /** Size, hash, magic bytes and per-kind schema of one payload. */
    private fun check(file: OtaManifest.OtaFile, data: ByteArray) {
        if (data.size.toLong() != file.bytes) {
            throw OtaManifest.Rejected("${file.path}: ${data.size} B, manifest says ${file.bytes} B")
        }
        if (sha256(data) != file.sha256) {
            throw OtaManifest.Rejected("${file.path}: SHA-256 mismatch")
        }
        OtaManifest.checkMagic(file.path, data)
        when (file.kind) {
            OtaManifest.Kind.REGISTRY -> OtaManifest.validateRegistry(data, allowedEngines)
            OtaManifest.Kind.PACK -> {
                val id = File(file.path).name.removeSuffix(".json")
                OtaManifest.validatePack(id, data)
            }
            OtaManifest.Kind.DICTIONARY -> verifyDictionary(file, data)
        }
    }

    /**
     * The dictionary delta is the only payload that can change pronunciation
     * for every voice, so it must carry a valid SLH-DSA certificate. Without the
     * native core there is no way to check it, and [NativeVoiceCore.PatchVerdict
     * .UNAVAILABLE] therefore rejects the update instead of trusting it.
     */
    private fun verifyDictionary(file: OtaManifest.OtaFile, data: ByteArray) {
        val cert = decode(file.cert, "${file.path}: certificate")
        val key = decode(file.publicKey, "${file.path}: public key")
        when (verify(data, cert, key)) {
            NativeVoiceCore.PatchVerdict.VALID -> Unit
            NativeVoiceCore.PatchVerdict.INVALID ->
                throw OtaManifest.Rejected("${file.path}: chữ ký không hợp lệ")
            NativeVoiceCore.PatchVerdict.UNAVAILABLE ->
                throw OtaManifest.Rejected("${file.path}: không xác minh được chữ ký")
        }
        // A verified delta must still be a delta of entries, nothing else.
        OtaManifest.checkMagic(file.path, data)
        if (!data.decodeToString().contains("\"dictionary\"")) {
            throw OtaManifest.Rejected("${file.path}: not a dictionary delta")
        }
    }

    private fun decode(text: String?, what: String): ByteArray {
        val bytes = text?.let(decode64)
            ?: throw OtaManifest.Rejected("$what is missing or not base64")
        if (bytes.isEmpty()) throw OtaManifest.Rejected("$what is empty")
        return bytes
    }

    /** Atomic swap: `current` becomes `previous`, `staging` becomes `current`. */
    private fun install() {
        val previous = File(base, "previous")
        previous.deleteRecursively()
        if (current.exists() && !current.renameTo(previous)) {
            throw OtaManifest.Rejected("cannot set aside the old generation")
        }
        if (!staging.renameTo(current)) {
            previous.renameTo(current) // put the old generation back
            throw OtaManifest.Rejected("cannot install the new generation")
        }
    }

    /** Delete what this run staged; the active generation is left alone. */
    fun rollback() {
        staging.deleteRecursively()
    }

    /** Drop the OTA generation entirely: the bundled assets serve again. */
    fun resetToBundled(): Boolean {
        staging.deleteRecursively()
        File(base, "previous").deleteRecursively()
        return !current.exists() || current.deleteRecursively()
    }

    private fun activeFile(path: String): File? {
        val name = path.removePrefix("voices/")
        val file = File(current, name)
        if (file.isFile) return file
        val data = bundled(path) ?: return null
        return File(base, "bundled-$name").also {
            it.parentFile?.mkdirs()
            it.writeBytes(data)
        }
    }

    /** `packs/pack_1.json` from the installed generation, else the asset. */
    private fun fileOrCurrent(name: String, assetPath: String): File {
        val file = File(current, name)
        if (file.isFile) return file
        val data = bundled(assetPath)
        if (data != null) {
            val copy = File(base, "bundled-$name")
            copy.parentFile?.mkdirs()
            copy.writeBytes(data)
            return copy
        }
        return file
    }

    private fun matches(file: File, entry: OtaManifest.OtaFile): Boolean =
        file.isFile && file.length() == entry.bytes && sha256(read(file)) == entry.sha256

    private fun read(file: File): ByteArray = try {
        file.readBytes()
    } catch (e: Exception) {
        throw OtaManifest.Rejected("cannot read ${file.name}: ${e.message}")
    }

    private fun fail(message: String): Result {
        rollback()
        return Result(Outcome.OFFLINE, message)
    }

    private fun lastCheckAt(): Long =
        try {
            stamp.readText().trim().toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        }

    private fun writeStamp(now: Long) {
        try {
            base.mkdirs()
            File(base, "last_check.tmp").writeText(now.toString())
            File(base, "last_check.tmp").renameTo(stamp)
        } catch (e: Exception) {
            // A clock we cannot store only costs an extra check next time.
        }
    }

    companion object {
        /** The 6 h window between automatic checks. */
        const val WINDOW_MS = 6L * 60 * 60 * 1000

        /** Pinned host: the same raw.githubusercontent.com base as the packs. */
        const val BASE_URL = "https://raw.githubusercontent.com/BachDaThan/vinext-voice/main"

        const val MANIFEST_URL = "$BASE_URL/voices/ota_manifest.json"

        fun fileUrl(path: String): String = "$BASE_URL/$path"

        /** `android.util.Base64` lives in the framework, so it is injected. */
        fun androidBase64(text: String): ByteArray? = try {
            android.util.Base64.decode(text, android.util.Base64.DEFAULT)
        } catch (t: Throwable) {
            null
        }

        fun sha256(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") {
                "%02x".format(it.toInt() and 0xFF)
            }

        /** Production wiring: real network, real native verifier, real assets. */
        fun create(context: Context): OtaContentUpdater {
            val fetch: (String) -> ByteArray? = { url ->
                try {
                    if (!url.startsWith(BASE_URL + "/")) null
                    else {
                        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 20_000
                        conn.setRequestProperty("User-Agent", "vinext-voice-android")
                        try {
                            if (conn.responseCode != 200) null
                            else conn.inputStream.readBytes().takeIf {
                                it.size <= OtaManifest.MAX_PAYLOAD_BYTES.toInt()
                            }
                        } finally {
                            conn.disconnect()
                        }
                    }
                } catch (t: Throwable) {
                    null // offline, DNS, TLS, timeout: the assets keep serving
                }
            }
            return OtaContentUpdater(
                root = context.filesDir,
                fetch = fetch,
                verify = NativeVoiceCore::verifyPatchSignature,
                bundled = { path ->
                    try {
                        context.assets.open(path).use { it.readBytes() }
                    } catch (e: Exception) {
                        null
                    }
                },
            )
        }
    }
}
