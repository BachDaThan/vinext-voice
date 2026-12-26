package com.vinext.voice

/**
 * The pinned download catalogue: every weight file of every engine, with the
 * size and SHA-256 the app is willing to install.
 *
 * This is the Kotlin twin of `voices/model_manifest.json` (the Python side and
 * `tests/test_models_manifest.py` read the same numbers and fail when the two
 * drift apart). Two rules:
 *
 *  - `sha256 == null` means "not confirmed against the publisher yet". The
 *    file is still listed (the UI must show its size) but [check] reports it,
 *    and EngineCatalog only accepts it once the Hub listing supplies the hash
 *    at download time.
 *  - duplicates are excluded on purpose: the ViZipVoice repo also carries
 *    `text_encoder_int8.int8.onnx` / `fm_decoder_int8.int8.onnx`, which are
 *    quantize-twice copies of the real files. Downloading them doubles the
 *    cache for zero quality, so [Engine.excluded] names them and never
 *    [Engine.files].
 *
 * Licenses (audited in LICENSES.md): vizipvoice Apache-2.0, piper-vi MIT,
 * kokoro Apache-2.0, vocos vocoder MIT.
 */
object EnginePins {

    /** One file the runtime opens; [path] is relative to the engine's repo. */
    data class Pinned(
        val path: String,
        val role: String,
        val size: Long?,
        val sha256: String?,
    ) {
        val name: String get() = path.substringAfterLast('/')
    }

    /** A support asset hosted outside the model repo (e.g. the vocoder). */
    data class Support(
        val name: String,
        val url: String,
        val size: Long?,
        val sha256: String?,
        val license: String,
        val role: String,
    )

    /**
     * An engine: what to download, what it may cost, and how a clone prompt of
     * a voice it has not recorded can be supplied.
     */
    data class Engine(
        val id: String,
        val title: String,
        val license: String,
        val sampleRate: Int,
        val repo: String,
        val revision: String,
        val files: List<Pinned>,
        val support: List<Support> = emptyList(),
        val excluded: List<String> = emptyList(),
        val voiceCount: Int = 0,
        val cloneMinSeconds: Int = 0,
        val cloneMaxSeconds: Int = 0,
    ) {
        /** True when every hash is pinned; false means "still to be verified". */
        val fullyPinned: Boolean get() = files.all { it.sha256 != null } &&
            support.all { it.sha256 != null }

        val allHashes: List<String> get() = files.mapNotNull { it.sha256 } +
            support.mapNotNull { it.sha256 }
    }

    // ------------------------------------------------------------------ engines

    /** ViZipVoice: Non-Autoregressive flow matching, INT8, 24 kHz, 30 presets. */
    val VIZIPVOICE = Engine(
        id = "vizipvoice",
        title = "ViZipVoice (Truyền cảm & Clone)",
        license = "Apache-2.0",
        sampleRate = 24_000,
        repo = "BachDaThan/ViZipVoice-ONNX-INT8",
        revision = "main",
        files = listOf(
            // Sizes reported by the model owner's manifest.json.
            Pinned("text_encoder.int8.onnx", "text_encoder", 5_317_497L, null),
            Pinned("fm_decoder.int8.onnx", "fm_decoder", 123_759_585L, null),
            Pinned("tokens.txt", "tokens", null, null),
            Pinned("model.json", "config", null, null),
            Pinned("config.json", "config", null, null),
            Pinned("voices", "voice_presets", null, null),
        ),
        support = listOf(
            // The flow-matching decoder emits 100-bin log-mel features; Vocos
            // turns them into audio. Hash published in the release metadata.
            Support(
                name = "vocos_24khz.onnx",
                url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                    "vocoder-models/vocos_24khz.onnx",
                size = 54_157_409L,
                sha256 = "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0",
                license = "MIT",
                role = "vocoder",
            ),
        ),
        excluded = listOf("text_encoder_int8.int8.onnx", "fm_decoder_int8.int8.onnx"),
        voiceCount = 30,
        cloneMinSeconds = 3,
        cloneMaxSeconds = 8,
    )

    /** Piper: VITS in one pass — the ~100 ms/sentence path for every vi voice. */
    val PIPER = Engine(
        id = "piper-vi",
        title = "Piper-Vi (Siêu tốc)",
        license = "MIT",
        sampleRate = 22_050,
        repo = "rhasspy/piper-voices",
        revision = "main",
        files = listOf(
            Pinned("vi/vi_VN/vais1000/medium/vi_VN-vais1000-medium.onnx", "model",
                63_201_294L, null),
            Pinned("vi/vi_VN/vais1000/medium/vi_VN-vais1000-medium.onnx.json", "config",
                4_860L, null),
        ),
        voiceCount = 1,
    )

    /** Kokoro: 54 multilingual voices, unchanged (Apache-2.0, 24 kHz). */
    val KOKORO = Engine(
        id = "kokoro",
        title = "Kokoro-82M (54 giọng đa ngôn ngữ)",
        license = "Apache-2.0",
        sampleRate = 24_000,
        repo = "onnx-community/Kokoro-82M-v1.0-ONNX",
        revision = "1939ad2a8e416c0acfeecc08a694d14ef25f2231",
        files = listOf(
            Pinned("onnx/model_uint8.onnx", "model", null, null),
            Pinned("tokenizer.json", "tokenizer", null, null),
        ),
        voiceCount = 54,
    )

    /** Control-panel order: the lightest phone can start with the first one. */
    val ENGINES: List<Engine> = listOf(PIPER, VIZIPVOICE, KOKORO)

    private val byId: Map<String, Engine> = ENGINES.associateBy { it.id }

    fun of(engineId: String): Engine =
        byId[engineId] ?: throw IllegalArgumentException("unknown engine $engineId")

    fun contains(engineId: String): Boolean = byId.containsKey(engineId)

    /** Voices each engine can speak without a download of its own presets. */
    fun voiceCount(engineId: String): Int = of(engineId).voiceCount

    /** Total download size of an engine, or null when a size is still unknown. */
    fun totalBytes(engineId: String): Long? {
        val engine = of(engineId)
        val sizes = engine.files.map { it.size } + engine.support.map { it.size }
        return if (sizes.any { it == null }) null else sizes.filterNotNull().sum()
    }

    /**
     * Self-consistency of the catalogue: problems the UI/CI must not ship.
     * Empty list = every invariant holds. Called by ModelStore.register and by
     * the JVM test so a typo cannot reach a device.
     */
    fun check(engineId: String): List<String> {
        val engine = of(engineId)
        val problems = ArrayList<String>()
        if (engine.license !in ALLOWED_LICENSES) {
            problems += "${engine.id}: license ${engine.license} is not allowed"
        }
        if (engine.files.isEmpty()) problems += "${engine.id}: no files"
        val names = engine.files.map { it.name }
        if (names.size != names.toSet().size) problems += "${engine.id}: duplicate file names"
        for (bad in engine.excluded) {
            if (bad in engine.files.map { it.path }) {
                problems += "${engine.id}: excluded file $bad is still in files"
            }
        }
        for (file in engine.files) {
            val hash = file.sha256
            if (hash != null && (hash.length != 64 || !hash.all { it in HEX })) {
                problems += "${engine.id}/${file.name}: malformed sha256"
            }
            val size = file.size
            if (size != null && size <= 0) problems += "${engine.id}/${file.name}: size $size"
        }
        for (support in engine.support) {
            val hash = support.sha256
            if (hash == null) problems += "${engine.id}/${support.name}: support hash not pinned"
            else if (hash.length != 64 || !hash.all { it in HEX }) {
                problems += "${engine.id}/${support.name}: malformed sha256"
            }
            if (!support.url.startsWith("https://")) {
                problems += "${engine.id}/${support.name}: support URL must be https"
            }
        }
        if (engine.cloneMaxSeconds > 0 && engine.cloneMinSeconds >= engine.cloneMaxSeconds) {
            problems += "${engine.id}: clone window ${engine.cloneMinSeconds}.." +
                "${engine.cloneMaxSeconds} s is empty"
        }
        return problems
    }

    private const val HEX = "0123456789abcdef"
    private val ALLOWED_LICENSES = setOf("Apache-2.0", "MIT", "CC-BY-4.0")
}
