package com.vinext.voice

import com.vinext.voice.synth.VoiceDsp

import com.vinext.voice.AutoCast.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auto-casting segmentation (Hạng mục 1.2): narration / "…" dialogue /
 * (…) thoughts / […] system boxes, acting tags stay narration, character
 * identity persists across a book through one stateful router.
 *
 * Runs the pure-Kotlin router; the native router is host-verified against
 * the same contract (scripts/host_test_voice_sdk.sh) and AutoCast prefers
 * it only when libvinext_voice_sdk.so is loaded (never on the JVM).
 */
class NarrativeRouterTest {

    private fun kinds(segments: List<AutoCast.Segment>) = segments.map { it.kind }

    @Test
    fun emptyAndPlainNarration() {
        assertEquals(emptyList<AutoCast.Segment>(), NarrativeRouter().route(""))
        val plain = NarrativeRouter().route("Trời hôm nay đẹp quá.")
        assertEquals(listOf(Kind.NARRATION), kinds(plain))
        assertEquals("Trời hôm nay đẹp quá.", plain[0].text)
        assertEquals(NarrativeRouter.NO_CHARACTER, plain[0].characterId)
    }

    @Test
    fun quotedDialogueThoughtAndSystemSplit() {
        val segments = NarrativeRouter().route(
            "Anh nói: \"Chào em.\" (Anh ấy nghĩ thầm.) [Hệ thống] Cảnh báo đóng cửa. Xong.",
        )
        assertEquals(
            listOf(Kind.NARRATION, Kind.DIALOGUE, Kind.NARRATION, Kind.THOUGHT, Kind.NARRATION, Kind.SYSTEM, Kind.NARRATION),
            kinds(segments),
        )
        assertEquals("Chào em.", segments[1].text) // delimiters excluded
        assertEquals("Anh ấy nghĩ thầm.", segments[3].text)
        assertEquals("Hệ thống", segments[5].text)
    }

    @Test
    fun segmentsTileInputMinusDelimiters() {
        val input = "Anh nói: \"Chào em.\" (Anh nghĩ vậy.) [Hệ thống] Xong."
        val joined = NarrativeRouter().route(input).joinToString("") { it.text }
        val expected = input.filterNot { it == '"' || it == '(' || it == ')' || it == '[' || it == ']' }
        assertEquals(expected, joined)
    }

    @Test
    fun actingTagsStayNarration() {
        val segments = NarrativeRouter().route("Cô ấy [cười] rồi nói tiếp.")
        assertEquals(listOf(Kind.NARRATION), kinds(segments))
        assertTrue(segments[0].text.contains("[cười]"))
    }

    @Test
    fun namedLineDialogueEnrollsAndPersists() {
        val router = NarrativeRouter()
        val first = router.route("- Minh: Chào bạn!\nAnh gật đầu. \"Cậu khỏe không?\"")
        val dialogue = first.filter { it.kind == Kind.DIALOGUE }
        assertEquals(2, dialogue.size)
        assertEquals("Chào bạn!", dialogue[0].text)
        // The unnamed quote belongs to the last enrolled speaker.
        assertEquals(dialogue[0].characterId, dialogue[1].characterId)
        assertTrue(dialogue[0].characterId >= 0)
        // A later passage through the same router keeps the identity.
        val later = router.route("\"Lại là tớ đây.\"")
        assertEquals(dialogue[0].characterId, later[0].characterId)
    }

    @Test
    fun distinctSpeakersGetDistinctIds() {
        val router = NarrativeRouter()
        val a = router.route("- Lan: Xin chào.")[0]
        val b = router.route("- Minh: Chào Lan.")[0]
        assertTrue(a.characterId != b.characterId)
        assertEquals(a.characterId, router.route("- Lan: Lại đây.")[0].characterId)
    }

    @Test
    fun unclosedDelimitersFallBackToNarration() {
        val quote = NarrativeRouter().route("Cô nói \"chưa đóng ngoặc")
        assertEquals(listOf(Kind.NARRATION), kinds(quote))
        assertEquals("Cô nói \"chưa đóng ngoặc", quote[0].text)
        val thought = NarrativeRouter().route("Anh nghĩ (chưa đóng")
        assertEquals(listOf(Kind.NARRATION), kinds(thought))
        val system = NarrativeRouter().route("Bảng [Hệ thống chưa đóng")
        assertEquals(listOf(Kind.NARRATION), kinds(system))
    }

    @Test
    fun escapedQuoteInsideDialogueDoesNotEndIt() {
        val segments = NarrativeRouter().route("\"Anh nói \\\"xin chào\\\" rồi im.\"")
        assertEquals(listOf(Kind.DIALOGUE), kinds(segments))
        assertTrue(segments[0].text.contains("xin chào"))
    }

    @Test
    fun blankSegmentsAreDropped() {
        val segments = NarrativeRouter().route("Mở đầu. \"\" (  ) kết thúc.")
        // Blank dialogue/thought segments are dropped; a whitespace-only
        // NARRATION span is kept so segments still tile the input minus
        // delimiters (see segmentsTileInputMinusDelimiters).
        assertTrue(segments.none { it.kind != Kind.NARRATION && it.text.isBlank() })
        assertTrue(segments.all { it.kind == Kind.NARRATION })
        assertEquals("Mở đầu. ", segments.first().text)
        assertEquals(" kết thúc.", segments.last().text)
    }

    // -------------------------------------------------------------- voiceFor

    private fun voice(id: String, engine: String = "vieneu-nano", lang: String = "vi") = SpeechVoice(
        RegistryVoice(
            id = id, engine = engine, name = id, voice = id, lang = lang,
            gender = null, region = null, style = null, age = null,
            license = "Apache-2.0", description = "", source = "", featured = null,
        ),
        VoiceDsp(),
    )

    private fun packOf(vararg genrePairs: Pair<String, String>): (SpeechVoice) -> RegistryPack? {
        val map = genrePairs.toMap()
        return { v ->
            map[v.id]?.let { RegistryPack("pack-" + v.id, "x.json", v.id, it, 1, "Apache-2.0") }
        }
    }

    @Test
    fun narrationKeepsBaseVoice() {
        val base = voice("vieneu-nano:A")
        val picked = AutoCast.voiceFor(AutoCast.Segment(Kind.NARRATION, "…", 3), base, listOf(base), packOf())
        assertEquals(base.id, picked.id)
    }

    @Test
    fun thoughtIsBaseVoiceLoweredOneSemitone() {
        val base = voice("vieneu-nano:A")
        val picked = AutoCast.voiceFor(AutoCast.Segment(Kind.THOUGHT, "…", 0), base, listOf(base), packOf())
        assertEquals(base.id, picked.id)
        assertEquals(-1.0, picked.dsp.pitchSemitones, 0.0)
    }

    @Test
    fun systemPrefersSystemPackVoiceInSamePool() {
        val base = voice("vieneu-nano:A")
        val sys = voice("vieneu-nano:Sys")
        val picked = AutoCast.voiceFor(
            AutoCast.Segment(Kind.SYSTEM, "Hệ thống", -1),
            base, listOf(base, sys), packOf(sys.id to "system"),
        )
        assertEquals(sys.id, picked.id)
    }

    @Test
    fun systemFallsBackToRadioCopyOfBase() {
        val base = voice("vieneu-nano:A")
        val picked = AutoCast.voiceFor(
            AutoCast.Segment(Kind.SYSTEM, "Hệ thống", -1),
            base, listOf(base), packOf(),
        )
        assertEquals(base.id, picked.id)
        assertTrue(picked.dsp.radio)
    }

    @Test
    fun systemVoiceFromAnotherEngineNeverWins() {
        val base = voice("vieneu-nano:A")
        val foreign = voice("kokoro:Sys", engine = "kokoro", lang = "en-US")
        val picked = AutoCast.voiceFor(
            AutoCast.Segment(Kind.SYSTEM, "Hệ thống", -1),
            base, listOf(base, foreign), packOf(foreign.id to "system"),
        )
        assertEquals(base.id, picked.id) // samePool guard: radio copy instead
        assertTrue(picked.dsp.radio)
    }

    @Test
    fun dialoguePickIsDeterministicAndNeverBase() {
        val base = voice("vieneu-nano:A")
        val pool = listOf(base, voice("vieneu-nano:B"), voice("vieneu-nano:C"))
        val segment = AutoCast.Segment(Kind.DIALOGUE, "…", 5)
        val first = AutoCast.voiceFor(segment, base, pool, packOf())
        val again = AutoCast.voiceFor(segment, base, pool, packOf())
        assertEquals(first.id, again.id)
        assertTrue(first.id != base.id)
        // A foreign-engine candidate must never be picked mid-utterance.
        val mixed = pool + voice("kokoro:X", engine = "kokoro", lang = "ja-JP")
        val picked = AutoCast.voiceFor(segment, base, mixed, packOf())
        assertEquals(first.id, picked.id)
    }

    @Test
    fun dialogueWithSingletonPoolKeepsBase() {
        val base = voice("vieneu-nano:A")
        val picked = AutoCast.voiceFor(
            AutoCast.Segment(Kind.DIALOGUE, "…", 0),
            base, listOf(base, voice("kokoro:X", engine = "kokoro", lang = "ja-JP")), packOf(),
        )
        assertEquals(base.id, picked.id)
    }

    @Test
    fun segmentSmokeThroughAutoCastEntryPoint() {
        // On the JVM the native router is absent; AutoCast must fall back.
        val segments = AutoCast.segment("Anh nói: \"Chào.\" Xong.")
        assertEquals(listOf(Kind.NARRATION, Kind.DIALOGUE, Kind.NARRATION), kinds(segments))
    }
}
