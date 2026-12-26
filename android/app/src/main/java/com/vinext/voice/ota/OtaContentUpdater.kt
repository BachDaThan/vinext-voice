package com.vinext.voice.ota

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
 *  5. any failure deletes the staging directory and leaves the bundled voices
 *     in charge ([rollback]), which is also what happens with no network at
 *     all.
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

    /**
     * Which pack id a path is allowed to carry. The pack files keep their old
     * URLs (`voices/packs/pack_1.json`) while their ids became descriptive
     * (`pack_daily`), so the file name is not the id — the registry says which
     * is which. A phone with no readable registry falls back to the file name.
     */
    private val packIdOf: (String) -> String? by lazy {
        val byFile = HashMap<String, String>()
        try {
            val bytes = bundled("voices/registry.json") ?: File(current, "registry.json").takeIf {
                it.isFile
            }?.readBytes()
            val packs = bytes?.decodeToString()?.let { JSONObject(it).optJSONArray("packs") }
            for (i in 0 until (packs?.length() ?: 0)) {
                val pack = packs!!.getJSONObject(i)
                byFile[pack.getString("file")] = pack.getString("id")
            }
        } catch (e: Exception) {
            // Nothing readable: the file name is all we have.
        }
        { path: String -> byFile[path] }
    }

    private val verifier = OtaVerifier(verify, decode64, allowedEngines, packIdOf)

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
        // A missing stamp means "never checked" - a fresh install must look
        // now, whatever the clock says. (Treating it as 0 made every check on
        // a test clock at 0 silently skip, and would do the same on a phone
        // whose clock is wrong.)
        val lastAt = lastCheckAt()
        if (!force && lastAt != null && now - lastAt < WINDOW_MS) {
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
            verifier.check(file, data)
            val target = File(staging, file.path.removePrefix("voices/"))
            target.parentFile?.mkdirs()
            target.writeBytes(data)
        }
        // One last look at the staged generation as a whole, then swap.
        OtaManifest.validateRegistry(read(File(staging, "registry.json")), allowedEngines)
        install()
        return Result(Outcome.UPDATED, "Đã cập nhật ${manifest.files.size} tệp giọng", manifest.files.size)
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

    private fun lastCheckAt(): Long? =
        try {
            stamp.readText().trim().toLongOrNull()
        } catch (e: Exception) {
            null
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

        fun sha256(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") {
                "%02x".format(it.toInt() and 0xFF)
            }
    }
}

/** `android.util.Base64` is framework-only, so the decoder is injected (JVM tests). */
private fun androidBase64(text: String): ByteArray? = try {
    android.util.Base64.decode(text, android.util.Base64.DEFAULT)
} catch (t: Throwable) {
    null
}
