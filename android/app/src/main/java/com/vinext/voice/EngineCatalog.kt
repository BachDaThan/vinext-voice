package com.vinext.voice

import com.vinext.voice.synth.KokoroSynthesizer
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * What the control panel can download, and where it really lives.
 *
 *  - the files of each engine come from [EnginePins] (the pinned catalogue that
 *    the Python side keeps in `voices/model_manifest.json`);
 *  - a pinned SHA-256 and size are used as-is; when a hash is not pinned yet
 *    the Hub model-tree API (`/api/models/{repo}/tree/{revision}?recursive=1`)
 *    supplies it at download time, and a file the Hub cannot describe is an
 *    error rather than a guess;
 *  - support assets (the Vocos vocoder) come from their own https URL;
 *  - licenses come from voices/registry.json (audited in LICENSES.md) and pass
 *    ModelStore's guard on register().
 *
 * Network happens only on explicit user action, on a background executor.
 */
object EngineCatalog {

    const val HF_API = "https://huggingface.co"

    /** ViZipVoice: quality + 3–8 s voice cloning (Apache-2.0, 24 kHz). */
    const val VIZIPVOICE = "vizipvoice"

    /** Piper VITS: one pass, ~100 ms/sentence (MIT, 22.05 kHz). */
    const val PIPER = "piper-vi"

    const val KOKORO = "kokoro"

    /** File name of the 24 kHz mel vocoder the flow matcher needs. */
    const val VOCODER = "vocos_24khz.onnx"

    /** Engine ids in control-panel order (see [EnginePins.ENGINES]). */
    val ENGINES: List<String> = EnginePins.ENGINES.map { it.id }

    /**
     * Legacy engine ids of the retired `vieneu-*` pair, mapped onto their
     * replacements. Only used to migrate stored preferences and voice ids:
     * nothing downloads them any more.
     */
    private val LEGACY: Map<String, String> = mapOf(
        "vieneu-turbo" to VIZIPVOICE,
        "vieneu-nano" to PIPER,
    )

    fun migrateEngineId(engineId: String): String = LEGACY[engineId] ?: engineId

    /** A HuggingFace repo at a revision the app was tested with. */
    data class Repo(val id: String, val revision: String)

    /** A file the runtime opens; it is stored under the last part of [path]. */
    data class RepoFile(
        val repo: Repo,
        val path: String,
        val size: Long? = null,
        val sha256: String? = null,
        val url: String? = null,
    ) {
        val name: String get() = path.substringAfterLast('/').ifEmpty { path.trimEnd('/') }
        val downloadUrl: String get() = url ?: "$HF_API/${repo.id}/resolve/${repo.revision}/$path"
    }

    private val VIZIPVOICE_REPO = Repo(
        EnginePins.VIZIPVOICE.repo, EnginePins.VIZIPVOICE.revision,
    )
    private val PIPER_REPO = Repo(EnginePins.PIPER.repo, EnginePins.PIPER.revision)
    private val KOKORO_REPO = Repo(EnginePins.KOKORO.repo, EnginePins.KOKORO.revision)

    /**
     * The files of an engine, exactly as pinned: weights first, then support
     * assets. [voices] names the Kokoro voice files (they live in the same
     * repo as the model, one per registry voice).
     */
    fun files(engineId: String, voices: List<RegistryVoice>): List<RepoFile> {
        val engine = EnginePins.of(migrateEngineId(engineId))
        val repo = when (engine.id) {
            VIZIPVOICE -> VIZIPVOICE_REPO
            PIPER -> PIPER_REPO
            else -> KOKORO_REPO
        }
        val pinned = engine.files.map { file ->
            RepoFile(repo, file.path, file.size, file.sha256)
        }
        val support = engine.support.map { asset ->
            RepoFile(Repo("vinext-voice/support", "pinned"), asset.name, asset.size,
                asset.sha256, asset.url)
        }
        if (engine.id != KOKORO) return pinned + support
        return pinned + support + voices.filter { it.engine == KOKORO }
            .map { RepoFile(KOKORO_REPO, "voices/${it.voice}.bin") }
    }

    /**
     * A pin may name a **directory** (`voices` for the 30 ViZipVoice prompts):
     * the Hub has no single URL for a directory, so the pin is expanded through
     * the repo listing into one entry per real file. A pin with an extension is
     * already a file and is returned as-is.
     */
    fun expand(files: List<RepoFile>, listing: (Repo) -> List<RemoteFile>): List<RepoFile> {
        val out = ArrayList<RepoFile>(files.size)
        for (file in files) {
            val isDirectory = !file.path.substringAfterLast('/').contains('.')
            if (!isDirectory || file.url != null) {
                out += file
                continue
            }
            val prefix = file.path.trimEnd('/') + "/"
            val children = try {
                listing(file.repo).filter { it.path.startsWith(prefix) }
            } catch (e: IOException) {
                // Fail closed: a directory we cannot enumerate is an error, not
                // "download nothing and pretend".
                throw IOException("${file.repo.id} has no listing for $prefix", e)
            }
            if (children.isEmpty()) throw IOException("${file.repo.id} has no files under $prefix")
            for (child in children.sortedBy { it.path }) {
                out += RepoFile(file.repo, child.path, child.size, child.sha256)
            }
        }
        return out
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

    /**
     * A vocoder file published inside [VIZIPVOICE_REPO] (`*vocos*.onnx` or
     * `*vocoder*.onnx`), or null when the repo carries none - then the pinned
     * sherpa-onnx release asset is used. The smallest candidate wins, so a
     * stray archive or test graph cannot shadow the 24 kHz model.
     */
    fun repoVocoder(listed: Collection<RemoteFile>): RepoFile? =
        listed.filter { file ->
            val name = file.path.substringAfterLast('/')
            name.endsWith(".onnx") && name.length > ".onnx".length &&
                (name.contains("vocos", ignoreCase = true) ||
                    name.contains("vocoder", ignoreCase = true))
        }.minByOrNull { it.size }?.let { file ->
            RepoFile(VIZIPVOICE_REPO, file.path, file.size, file.sha256)
        }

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

    /**
     * The download spec of an engine: exactly its [files]. A pinned hash wins;
     * otherwise the Hub listing must know the file (a 404 is an IOException,
     * never an unpinned download). [list] is injectable for tests.
     */
    fun engineSpec(
        engineId: String,
        registry: VoiceRegistry,
        list: (Repo) -> List<RemoteFile> = ::listFiles,
    ): ModelStore.EngineSpec {
        val id = migrateEngineId(engineId)
        val listings = HashMap<Repo, Map<String, RemoteFile>>()
        fun byPath(repo: Repo): Map<String, RemoteFile> =
            listings.getOrPut(repo) { list(repo).associateBy { it.path } }
        // The vocoder may be published inside the model repo itself. Prefer
        // that copy - its size and hash come from the same listing - and keep
        // the pinned release asset only as the fallback for a repo without one.
        val pinnedFiles = files(id, registry.voices)
        val inRepo = if (id == VIZIPVOICE) repoVocoder(byPath(VIZIPVOICE_REPO).values) else null
        val chosen = if (inRepo == null) pinnedFiles
        else pinnedFiles.filterNot { it.name == VOCODER } + inRepo
        // A directory pin is expanded through the same listing, fetched once.
        val files = expand(chosen) { repo -> byPath(repo).values.toList() }
        return ModelStore.EngineSpec(
            id = id,
            license = registry.enginesLicense(id).orEmpty(),
            repoId = EnginePins.of(id).repo,
            files = files.map { f ->
                // A pinned hash wins; a file the Hub does not list is an
                // IOException, never a silent unpinned download.
                val remote = if (f.url != null) null else
                    byPath(f.repo)[f.path.trimEnd('/')]
                        ?: throw IOException("${f.repo.id} has no ${f.path}")
                ModelStore.FileSpec(
                    name = f.name,
                    url = f.downloadUrl,
                    sha256 = f.sha256 ?: remote?.sha256,
                    size = f.size ?: remote?.size ?: 0L,
                )
            },
        )
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "?"
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1_000_000 -> "%.0f MB".format(bytes / 1e6)
        else -> "%.0f KB".format(bytes / 1e3)
    }

    /** Pinned size of an engine for the control panel, or "?" when unknown. */
    fun pinnedSize(engineId: String): String =
        EnginePins.totalBytes(migrateEngineId(engineId))?.let(::formatSize) ?: "?"
}
