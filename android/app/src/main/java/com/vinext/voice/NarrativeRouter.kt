package com.vinext.voice

import com.vinext.voice.synth.VoiceDsp

/**
 * Auto-casting segmentation for reader prose (Hạng mục 1.2): narration,
 * `"..."` dialogue, `(...)` inner thought and `[System]` panels are routed
 * to different voices so a chapter sounds acted instead of flat.
 *
 * Pure-Kotlin mirror of ViNext `vxs_narrative.c` (same delimiters, same
 * `- Name: ...` line form, same "last speaker keeps the voice" rule, same
 * Anonymous/Internal enrolment). When the native SDK is present its router
 * (2048-bit HDC character vectors) is used instead — see [AutoCast.segment]
 * — and this implementation is the fallback the JVM tests exercise.
 *
 * Deliberate deviation from the C original, applied to BOTH paths: known
 * acting tags (`[cười]`, `[thở dài]`, ...) are narration, not system
 * panels. [Chunker.preprocessEmojis] turns laughter into exactly those
 * brackets, and routing them to a system voice would read the tag aloud.
 */
object AutoCast {

    enum class Kind { NARRATION, DIALOGUE, THOUGHT, SYSTEM }

    data class Segment(val kind: Kind, val text: String, val characterId: Int)

    /** Bracketed acting tags the VieNeu models understand as cues. */
    private val ACTING_TAGS = setOf(
        "cười", "thở dài", "hắng giọng", "khóc nhẹ", "chuckle", "sigh", "clear throat",
    )

    fun isActingTag(bracketContent: String): Boolean =
        bracketContent.trim().lowercase() in ACTING_TAGS

    /**
     * Segments of [text] in source order. Prefers the stateful native
     * router (character identity survives across utterances); falls back to
     * a fresh Kotlin [NarrativeRouter] per passage. Delimiters are excluded
     * from segment text, mirroring the C contract (host-verified).
     */
    fun segment(text: String, router: NarrativeRouter = NarrativeRouter()): List<Segment> {
        NativeVoiceCore.route(text)?.let { routed ->
            val out = routed.mapNotNull { r ->
                val kind = Kind.values().getOrNull(r.kind) ?: return@mapNotNull null
                if (kind == Kind.SYSTEM && isActingTag(r.text)) {
                    Segment(Kind.NARRATION, "[${r.text}]", r.characterId)
                } else {
                    Segment(kind, r.text, r.characterId)
                }
            }
            if (out.isNotEmpty()) return out
        }
        return router.route(text)
    }

    /**
     * The voice that speaks [segment] when [base] narrates the passage.
     * Candidates are restricted to the base voice's engine AND language so
     * the sample rate never changes mid-utterance (the sink contract);
     * character pitch is carried by the DSP copy, not by resampling.
     */
    fun voiceFor(
        segment: Segment,
        base: SpeechVoice,
        candidates: List<SpeechVoice>,
        packOf: (SpeechVoice) -> RegistryPack?,
    ): SpeechVoice = when (segment.kind) {
        Kind.NARRATION -> base
        Kind.THOUGHT -> SpeechVoice(
            base.entry,
            base.dsp.copy(pitchSemitones = (base.dsp.pitchSemitones - 1.0).coerceIn(-6.0, 6.0)),
        )
        Kind.SYSTEM -> candidates.firstOrNull { packOf(it)?.genre == "system" }
            ?.takeIf { samePool(it, base) }
            ?: SpeechVoice(base.entry, VoiceDsp(
                pitchSemitones = base.dsp.pitchSemitones,
                speed = base.dsp.speed,
                brightnessDb = base.dsp.brightnessDb,
                reverbMix = base.dsp.reverbMix,
                radio = true,
            ))
        Kind.DIALOGUE -> {
            val pool = candidates.filter { samePool(it, base) }.sortedBy { it.id }
            if (pool.size <= 1) {
                base
            } else {
                var pick = pool[(segment.characterId.coerceAtLeast(0) * 31 + 7) % pool.size]
                if (pick.id == base.id) pick = pool[(pool.indexOf(pick) + 1) % pool.size]
                pick
            }
        }
    }

    private fun samePool(voice: SpeechVoice, base: SpeechVoice): Boolean =
        voice.engine == base.engine && voice.entry.lang == base.entry.lang
}

/**
 * Stateful Kotlin narrative router: character enrolment (`- Name: ...`
 * lines) and the "last speaker" rule persist across [route] calls when the
 * same instance is reused for a whole book — the engine keeps one.
 */
class NarrativeRouter {

    private val characterIds = LinkedHashMap<String, Int>()
    private var lastCharacter = -1

    fun character(name: String): Int {
        val key = name.trim()
        if (key.isEmpty() || key.length >= 32) return lastCharacter
        val id = characterIds.getOrPut(key) { characterIds.size }
        lastCharacter = id
        return id
    }

    private fun lastOrEnroll(fallback: String): Int =
        if (lastCharacter >= 0) lastCharacter else character(fallback)

    fun route(text: String): List<AutoCast.Segment> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<AutoCast.Segment>()
        var narrationStart = 0
        var p = 0
        val n = text.length

        fun emitNarration(until: Int) {
            if (until > narrationStart) {
                out += AutoCast.Segment(
                    AutoCast.Kind.NARRATION,
                    text.substring(narrationStart, until),
                    NO_CHARACTER,
                )
            }
        }

        fun findUnescaped(from: Int, ch: Char, limit: Int): Int {
            var i = from
            while (i < limit) {
                if (text[i] == '\\' && i + 1 < limit) { i += 2; continue }
                if (text[i] == ch) return i
                i++
            }
            return -1
        }

        fun lineDialoguePrefix(at: Int): Boolean =
            at + 1 < n && text[at] == '-' && text[at + 1] == ' ' &&
                (at == 0 || text[at - 1] == '\n')

        while (p < n) {
            val c = text[p]
            val special = c == '[' || c == '(' || c == '"' || (c == '-' && lineDialoguePrefix(p))
            if (!special) { p++; continue }

            var kind: AutoCast.Kind? = null
            var characterId = NO_CHARACTER
            var contentStart = p
            var contentEnd = p
            var after = p + 1

            when (c) {
                '[' -> {
                    val close = findUnescaped(p + 1, ']', n)
                    if (close < 0) { p++; continue }
                    val content = text.substring(p + 1, close)
                    kind = if (AutoCast.isActingTag(content)) null else AutoCast.Kind.SYSTEM
                    if (kind == null) { p++; continue }
                    contentStart = p + 1; contentEnd = close; after = close + 1
                }
                '(' -> {
                    val close = findUnescaped(p + 1, ')', n)
                    if (close < 0) { p++; continue }
                    kind = AutoCast.Kind.THOUGHT
                    characterId = lastOrEnroll("Internal")
                    contentStart = p + 1; contentEnd = close; after = close + 1
                }
                '"' -> {
                    val close = findUnescaped(p + 1, '"', n)
                    if (close < 0) { p++; continue }
                    kind = AutoCast.Kind.DIALOGUE
                    characterId = lastOrEnroll("Anonymous")
                    contentStart = p + 1; contentEnd = close; after = close + 1
                }
                '-' -> {
                    var lineEnd = p + 2
                    while (lineEnd < n && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
                    var q = p + 2
                    kind = AutoCast.Kind.DIALOGUE
                    var colon = q
                    while (colon < lineEnd && text[colon] != ':' && text[colon] != '"') colon++
                    if (colon < lineEnd && text[colon] == ':' && colon > q) {
                        val name = text.substring(q, colon).trim()
                        if (name.length < 32) characterId = character(name)
                        q = colon + 1
                        while (q < lineEnd && (text[q] == ' ' || text[q] == '\t')) q++
                    } else {
                        characterId = lastOrEnroll("Anonymous")
                    }
                    if (q < lineEnd && text[q] == '"') {
                        val close = findUnescaped(q + 1, '"', lineEnd)
                        if (close >= 0) {
                            contentStart = q + 1; contentEnd = close; after = close + 1
                        } else {
                            contentStart = q; contentEnd = lineEnd; after = lineEnd
                        }
                    } else {
                        contentStart = q; contentEnd = lineEnd; after = lineEnd
                    }
                }
            }

            val resolvedKind = kind ?: continue
            emitNarration(p)
            if (resolvedKind == AutoCast.Kind.DIALOGUE || resolvedKind == AutoCast.Kind.THOUGHT) {
                if (characterId >= 0) lastCharacter = characterId
            }
            out += AutoCast.Segment(resolvedKind, text.substring(contentStart, contentEnd), characterId)
            p = after
            narrationStart = after
        }
        emitNarration(n)
        return out.filter { it.text.isNotBlank() || it.kind == AutoCast.Kind.NARRATION && it.text.isNotEmpty() }
            .filter { it.text.isNotEmpty() }
    }

    companion object {
        const val NO_CHARACTER = -1
    }
}
