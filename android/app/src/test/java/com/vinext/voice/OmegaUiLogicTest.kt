package com.vinext.voice

import com.vinext.voice.synth.VoiceDsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure logic behind the slimmed UI (Hạng mục 2): the Filter button badge
 * count, voice-card engine/pack badges and the deterministic avatar hue.
 * Views themselves (BottomSheet, waveform drawing) need a device/emulator.
 */
class OmegaUiLogicTest {

    private fun voice(
        id: String,
        engine: String = "vieneu-nano",
        lang: String = "vi",
        gender: String? = null,
    ) = SpeechVoice(
        RegistryVoice(
            id = id, engine = engine, name = id.substringAfter(':'), voice = id, lang = lang,
            gender = gender, region = null, style = null, age = null,
            license = "Apache-2.0", description = "", source = "", featured = null,
        ),
        VoiceDsp(),
    )

    @Test
    fun filterBadgeCountsEveryActiveCondition() {
        assertEquals(0, VoiceFilter().activeCount())
        assertEquals(1, VoiceFilter(chips = setOf(VoiceFilter.Chip.ANIME)).activeCount())
        assertEquals(2, VoiceFilter(chips = setOf(VoiceFilter.Chip.ANIME, VoiceFilter.Chip.MALE)).activeCount())
        val full = VoiceFilter(
            chips = setOf(VoiceFilter.Chip.ANIME),
            region = "bac", style = "chibi", pack = "pack_anime",
        )
        assertEquals(4, full.activeCount())
        // The query is not a filter condition and must not raise the badge.
        assertEquals(4, full.copy(query = "hikari").activeCount())
    }

    @Test
    fun engineBadgeNamesTheThreeEngines() {
        val nano = VoiceCard(voice("vieneu-nano:A"), null)
        val turbo = VoiceCard(voice("vieneu-turbo:B", engine = "vieneu-turbo"), null)
        val kokoro = VoiceCard(voice("kokoro:C", engine = "kokoro", lang = "en-US"), null)
        assertEquals("Nano", nano.engineLabel)
        assertEquals("Turbo", turbo.engineLabel)
        assertEquals("Kokoro", kokoro.engineLabel)
    }

    @Test
    fun packBadgeShowsPackTitleOnlyForPackVoices() {
        val pack = RegistryPack("pack_anime", "packs/anime.json", "Anime", "anime", 100, "Apache-2.0")
        val preset = VoiceCard(voice("vieneu-nano:A"), null)
        val packed = VoiceCard(voice("vieneu-nano:A (biến thể)"), pack)
        assertNull(preset.packLabel)
        assertEquals("Anime", packed.packLabel)
    }

    @Test
    fun avatarHueIsDeterministicAndGenreLed() {
        val anime = RegistryPack("pack_anime", "packs/anime.json", "Anime", "anime", 9, "Apache-2.0")
        val card = VoiceCard(voice("vieneu-nano:A"), anime)
        assertEquals(VoiceCard.avatarHueFor("vieneu-nano", "anime", null), card.avatarHue, 0.0f)
        assertEquals("A", card.avatarLetter)
        // Same inputs → same hue on every recomposition/bind.
        val again = VoiceCard(voice("vieneu-nano:A"), anime)
        assertEquals(card.avatarHue, again.avatarHue, 0.0f)
        assertTrue(card.avatarHue in 0f..360f)
    }

    @Test
    fun avatarLetterHandlesBlankNames() {
        val card = VoiceCard(voice("vieneu-nano: "), null)
        assertEquals("?", card.avatarLetter)
    }

    @Test
    fun avatarHueDiffersByEngineForPresets() {
        val nano = VoiceCard.avatarHueFor(EngineCatalog.NANO, null, null)
        val turbo = VoiceCard.avatarHueFor(EngineCatalog.TURBO, null, null)
        val kokoro = VoiceCard.avatarHueFor(EngineCatalog.KOKORO, null, null)
        assertTrue(nano != turbo && turbo != kokoro && nano != kokoro)
    }
}
