package com.vinext.voice.synth

import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * The voices ViZipVoice can speak without recording anything: the 30 reference
 * prompts shipped with the model package (`voices/<name>.wav` + `.txt`
 * transcript). Index 0..29 is what `preset_index` in voices/registry.json names.
 *
 * A prompt is **not** a speaker embedding: ZipVoice is zero-shot, so the prompt
 * is literally "this audio, and this transcript". That is why [Prompt] carries
 * the mel features and the token ids together — the two must describe the same
 * clip or the clone drifts.
 *
 * User clones (3–8 s) live beside the presets through [CloneStore]: a `.wav`
 * plus a `.txt` sidecar in `filesDir/clones/`, validated by [checkClip] before
 * they are allowed to replace a preset.
 */
class ZipVoiceVoices private constructor(
    /** Preset display names, index = `preset_index` of the registry. */
    val names: List<String>,
    private val dir: File,
) {

    /** A validated reference: audio plus what it says. */
    class Prompt(
        val name: String,
        val transcript: String,
        /** `(frames, MEL_BINS)` log-mel features, already scaled. */
        val features: Array<FloatArray>,
    ) {
        val frames: Int get() = features.size
    }

    val size: Int get() = names.size

    fun nameAt(index: Int): String = names[((index % names.size) + names.size) % names.size]

    /** The 3–8 s clip of [index], or null when the package lost it. */
    fun clipAt(index: Int): File? {
        val file = File(dir, "${nameAt(index)}.wav")
        return if (file.isFile) file else null
    }

    /** The prompt of preset [index], or null when the package lacks it. */
    fun promptAt(index: Int): Prompt? {
        val name = nameAt(index)
        val clip = clipAt(index) ?: return null
        return prompt(clip, name, transcriptAt(index))
    }

    /** Transcript sidecar of a preset (empty when the package has none). */
    fun transcriptAt(index: Int): String {
        val file = File(dir, "${nameAt(index)}.txt")
        return if (file.isFile) file.readText().trim() else ""
    }

    /**
     * Load every prompt of the package, computing mel features once. Prompts
     * that fail validation are skipped with a report instead of throwing: one
     * broken preset must not make the other 29 unusable.
     */
    fun prompts(report: (String) -> Unit = {}): List<Prompt> {
        val out = ArrayList<Prompt>(names.size)
        for (name in names) {
            val wav = File(dir, "$name.wav")
            val txt = File(dir, "$name.txt")
            val transcript = if (txt.isFile) txt.readText().trim() else ""
            if (!wav.isFile || transcript.isEmpty()) {
                report("preset $name: missing wav or transcript")
                continue
            }
            val prompt = prompt(wav, name, transcript)
            if (prompt == null) {
                report("preset $name: not a readable 16-bit PCM wav")
                continue
            }
            out += prompt
        }
        return out
    }

    companion object {
        /** Reference clip window of the engine (registry: clone_seconds 3..8). */
        const val MIN_SECONDS = 3.0
        const val MAX_SECONDS = 8.0

        /** A prompt shorter than this after validation cannot clone anything. */
        const val MIN_SAMPLES = (MIN_SECONDS * ZipVoiceFrontEnd.SAMPLE_RATE).toInt()

        /**
         * Index the package's preset names. `model.json` wins (it is the
         * publisher's own order); otherwise the sorted `voices` wav stems are
         * used, which is stable and matches the Python side.
         */
        fun load(modelDir: File): ZipVoiceVoices {
            val voicesDir = File(modelDir, "voices")
            val fromModel = readModelJson(File(modelDir, "model.json"))
            val names = fromModel.ifEmpty {
                (voicesDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: emptyArray())
                    .map { it.nameWithoutExtension }
                    .sorted()
            }
            return ZipVoiceVoices(names, voicesDir)
        }

        private fun readModelJson(file: File): List<String> {
            if (!file.isFile) return emptyList()
            return try {
                val root = JSONObject(file.readText())
                val array = root.optJSONArray("voices") ?: root.optJSONArray("presets")
                    ?: return emptyList()
                (0 until array.length()).mapNotNull { i ->
                    when (val item = array.get(i)) {
                        is String -> item
                        is JSONObject -> item.optString("name").takeIf { it.isNotEmpty() }
                        else -> null
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

        /**
         * One prompt from a clip file and its transcript: 16-bit PCM, mel
         * features scaled exactly like the reference front-end. Null when the
         * file is not readable 16-bit PCM.
         */
        fun prompt(clip: File, name: String, transcript: String): Prompt? {
            val samples = readWav16(clip) ?: return null
            if (samples.isEmpty()) return null
            return Prompt(name, transcript, ZipVoiceFrontEnd.logMel(samples))
        }

        /** Read 16-bit mono PCM (or the first channel of a stereo file). */
        fun readWav16(file: File): FloatArray? = try {
            Pcm.readWav16(file.readBytes())
        } catch (e: Exception) {
            null
        }

        /**
         * Validate a clone clip before it is allowed to replace a preset.
         * Returns null when the clip is usable, else the reason — a bad prompt
         * is the only reliable way to make ZipVoice produce garbage, so this
         * fails closed instead of padding or trimming silently.
         */
        fun checkClip(file: File, sampleRate: Int, seconds: Double): String? {
            if (!file.isFile) return "clip not found: ${file.name}"
            if (abs(seconds - 0.0) < 1e-9) return "clip is empty"
            if (seconds < MIN_SECONDS * 0.95) {
                return "clip is %.1f s, need %.0f-%.0f s".format(seconds, MIN_SECONDS, MAX_SECONDS)
            }
            if (seconds > MAX_SECONDS * 1.05) {
                return "clip is %.1f s, need %.0f-%.0f s".format(seconds, MIN_SECONDS, MAX_SECONDS)
            }
            if (sampleRate < 8_000) return "sample rate $sampleRate Hz is too low"
            val samples = readWav16(file) ?: return "not a 16-bit PCM wav"
            if (samples.isEmpty()) return "clip has no samples"
            var peak = 0f
            var energy = 0.0
            for (v in samples) {
                peak = maxOf(peak, abs(v))
                energy += v.toDouble() * v.toDouble()
            }
            if (peak <= 1e-4f) return "clip is silent"
            if (peak > 0.999f) return "clip is clipping (peak %.3f)".format(peak)
            val rms = kotlin.math.sqrt(energy / samples.size)
            if (rms < 0.005) return "clip is too quiet (rms %.4f)".format(rms)
            return null
        }
    }
}

/**
 * Named clones on the device: `filesDir/clones/<name>.wav` + `.txt`, written
 * atomically (temp file + rename) so a kill mid-record cannot leave a half wav
 * that would be accepted as a prompt.
 */
class CloneStore(private val dir: File) {

    fun file(name: String): File = File(dir, "$name.wav")
    fun transcriptFile(name: String): File = File(dir, "$name.txt")

    fun names(): List<String> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: emptyArray())
            .map { it.nameWithoutExtension }
            .sorted()

    /** Store [wav] and its transcript for [name]; returns null on success. */
    fun put(name: String, wav: ByteArray, transcript: String, seconds: Double): String? {
        if (!dir.isDirectory && !dir.mkdirs()) return "cannot create $dir"
        val tmp = File(dir, ".$name.wav.tmp")
        tmp.writeBytes(wav)
        val problem = ZipVoiceVoices.checkClip(tmp, ZipVoiceFrontEnd.SAMPLE_RATE, seconds)
        if (problem != null) {
            tmp.delete()
            return problem
        }
        val target = file(name)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return "cannot rename into ${target.name}"
        }
        transcriptFile(name).writeText(transcript.trim())
        return null
    }

    fun remove(name: String): Boolean {
        transcriptFile(name).delete()
        return file(name).delete()
    }
}
