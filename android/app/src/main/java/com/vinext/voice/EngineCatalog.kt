package com.vinext.voice

import com.vinext.voice.synth.KokoroSynthesizer
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * What the control panel can download, and where it really lives:
 *
 *  - the files each engine opens ([files]), nothing else of their repos;
 *  - byte sizes and SHA-256 come from the HuggingFace model-tree API
 *    (`/api/models/{repo}/tree/{revision}?recursive=1`) at download time;
 *  - licenses come from voices/registry.json (audited in LICENSES.md) and
 *    pass ModelStore's guard on register().
 *
 * Network happens only on explicit user action, on a background executor.
 */
object EngineCatalog {

    const val HF_API = "https://huggingface.co"
    const val NANO = "vieneu-nano"

    const val TURBO = "vieneu-turbo"
    const val KOKORO = "kokoro"

    /** In the order of the control panel; the smallest phone can start with the first. */
    val ENGINES: List<String> = listOf(NANO, TURBO, KOKORO)

    /** A HuggingFace repo at a revision the app was tested with. */
    data class Repo(val id: String, val revision: String)

    /** A file the runtime opens; it is stored under the last part of [path]. */
    data class RepoFile(val repo: Repo, val path: String) {
        val name: String get() = path.substringAfterLast('/')
        val url: String get() = "$HF_API/${repo.id}/resolve/${repo.revision}/$path"
    }

    private val NANO_REPO =
        Repo("pnnbao-ump/VieNeu-TTS-v3-Nano", "58743fbdfbc6675cfdbe7b6f6d75489660cb16d9")
    private val TURBO_REPO =
        Repo("pnnbao-ump/VieNeu-TTS-v3-Turbo", "b5daee790bf7f94da74232259b4d8388dd2b80a7")
    private val CODEC_REPO = Repo(
        "OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX", "ceff0d0749bfb3fa2d61149794ec6feef0d1e1ae",
    )
    private val KOKORO_REPO =
        Repo("onnx-community/Kokoro-82M-v1.0-ONNX", "1939ad2a8e416c0acfeecc08a694d14ef25f2231")

    /** [voices]: the registry, which names the voice files of Kokoro. */
    fun files(engineId: String, voices: List<RegistryVoice>): List<RepoFile> = when (engineId) {
        NANO -> listOf(
            "text_encoder.onnx", "duration_predictor.onnx", "vector_estimator.onnx",
            "codec_decoder.onnx", "config.json", "constants.npz",
        ).map { RepoFile(NANO_REPO, it) }
        // The 8-bit backbone: a third of the size and faster than float32.
        TURBO -> listOf(
            "vieneu_prefill.onnx", "vieneu_decode_step.onnx", "vieneu_acoustic_cached.onnx",
            "vieneu_backbone_shared.data", "vieneu_v3_heads.npz", "config.json", "tokenizer.json",
        ).map { RepoFile(TURBO_REPO, "onnx_int8/$it") } + listOf(
            "moss_audio_tokenizer_decode_step.onnx", "moss_audio_tokenizer_decode_shared.data",
            "codec_browser_onnx_meta.json",
        ).map { RepoFile(CODEC_REPO, it) }
        KOKORO -> listOf(
            RepoFile(KOKORO_REPO, "onnx/${KokoroSynthesizer.MODEL}"),
            RepoFile(KOKORO_REPO, "tokenizer.json"),
        ) + voices.filter { it.engine == KOKORO }.map { RepoFile(KOKORO_REPO, "voices/${it.voice}.bin") }
        else -> throw IllegalArgumentException("unknown engine $engineId")
    }

    /** Where the voice packs of registry.json live. */
    const val RAW_BASE =
        "https://raw.githubusercontent.com/BachDaThan/vinext-voice/main"

    /**
     * The download spec of a voice pack (scripts/gen_packs.py): one MIT JSON of
     * 20 to 40 KB, no weights and no audio. Each can be fetched and removed on
     * its own, like an engine.
     */
    fun packSpec(pack: RegistryPack, base: String = RAW_BASE): ModelStore.EngineSpec =
        ModelStore.EngineSpec(
            id = pack.id,
            license = pack.license,
            repoId = "BachDaThan/vinext-voice#voices/packs",
            files = listOf(ModelStore.FileSpec("${pack.id}.json", "$base/${pack.file}", null)),
        )

    /** [sha256] is null for small files that are not in Git LFS. */
    data class RemoteFile(val path: String, val size: Long, val sha256: String?)

    /** Parse a model-tree API response (a JSON array). */
    fun parseTree(body: String): List<RemoteFile> {
        val root = JSONArray(body)
        return (0 until root.length()).map { root.getJSONObject(it) }
            .filter { it.optString("type") == "file" }
            .map { item ->
                RemoteFile(
                    path = item.getString("path"),
                    size = item.optLong("size", 0L),
                    sha256 = item.optJSONObject("lfs")?.optString("oid")
                        ?.takeIf { it.length == 64 },
                )
            }
    }

    /** Throws IOException on network problems; the UI shows the message. */
    private fun listFiles(repo: Repo): List<RemoteFile> {
        val url = "$HF_API/api/models/${repo.id}/tree/${repo.revision}?recursive=1"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "vinext-voice-android")
        return try {
            if (conn.responseCode != 200) {
                throw IOException("HF tree API ${conn.responseCode} for ${repo.id}")
            }
            parseTree(conn.inputStream.readBytes().decodeToString())
        } finally {
            conn.disconnect()
        }
    }

    /** The download spec of an engine: exactly its [files], or an IOException. */
    fun engineSpec(
        engineId: String,
        registry: VoiceRegistry,
        list: (Repo) -> List<RemoteFile> = ::listFiles,
    ): ModelStore.EngineSpec {
        val files = files(engineId, registry.voices)
        val listings = files.map { it.repo }.distinct()
            .associateWith { repo -> list(repo).associateBy { it.path } }
        return ModelStore.EngineSpec(
            id = engineId,
            license = registry.enginesLicense(engineId).orEmpty(),
            repoId = files.first().repo.id,
            files = files.map { f ->
                val remote = listings.getValue(f.repo)[f.path]
                    ?: throw IOException("${f.repo.id} has no ${f.path}")
                ModelStore.FileSpec(f.name, f.url, remote.sha256, remote.size)
            },
        )
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "?"
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1_000_000 -> "%.0f MB".format(bytes / 1e6)
        else -> "%.0f KB".format(bytes / 1e3)
    }
}
