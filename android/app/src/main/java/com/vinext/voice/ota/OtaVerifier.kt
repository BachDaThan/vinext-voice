package com.vinext.voice.ota

import com.vinext.voice.NativeVoiceCore
import java.io.File

/**
 * Everything a payload must prove before the updater may stage it: exact size,
 * SHA-256, magic bytes, and the schema of its own kind.
 *
 * The dictionary delta is the one payload that changes how *every* voice reads
 * a word, so it must carry a valid SLH-DSA certificate; when the native core
 * cannot check it ([NativeVoiceCore.PatchVerdict.UNAVAILABLE]) the update is
 * refused rather than trusted.
 */
class OtaVerifier(
    private val verify: (payload: ByteArray, cert: ByteArray, key: ByteArray) -> NativeVoiceCore.PatchVerdict,
    private val decode64: (String) -> ByteArray?,
    private val allowedEngines: Collection<String>,
    /** Pack id the registry assigns to a pack path; null when it lists none. */
    private val packIdOf: (String) -> String? = { null },
) {

    /** Size, hash, magic bytes and per-kind schema of one payload. */
    fun check(file: OtaManifest.OtaFile, data: ByteArray) {
        if (data.size.toLong() != file.bytes) {
            throw OtaManifest.Rejected("${file.path}: ${data.size} B, manifest says ${file.bytes} B")
        }
        if (OtaContentUpdater.sha256(data) != file.sha256) {
            throw OtaManifest.Rejected("${file.path}: SHA-256 mismatch")
        }
        OtaManifest.checkMagic(file.path, data)
        when (file.kind) {
            OtaManifest.Kind.REGISTRY -> OtaManifest.validateRegistry(data, allowedEngines)
            OtaManifest.Kind.PACK -> {
                // pack_1.json may legitimately carry the id pack_daily: the
                // registry pairs the two, and only it may say so.
                val id = packIdOf(file.path) ?: File(file.path).name.removeSuffix(".json")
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
}
