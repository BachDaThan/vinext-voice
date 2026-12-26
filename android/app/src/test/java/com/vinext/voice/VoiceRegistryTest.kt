package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Registry invariants on the SHIPPED asset (the copy the service actually
 * reads): schema, voice count, id uniqueness, defaults wiring, enums.
 * Drift between voices/registry.json and the asset is prevented at the
 * source by scripts/gen_android_assets.py (sync step) and on the Python side
 * by tests/test_registry.py.
 */
class VoiceRegistryTest {

    private val registry: VoiceRegistry =
        VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText(Charsets.UTF_8))

    @Test
    fun schemaAndCount() {
        // fromJson() itself enforces the schema (throws on mismatch) — the
        // assertions here pin the rest of the shape.
        // 54 Kokoro + 33 ViZipVoice = 87. There is no third engine: the two
        // VieNeu engines of 10.x are gone, their ids survive as aliases.
        assertEquals(87, registry.voices.size)
        assertEquals(54, registry.voices.count { it.engine == "kokoro" })
        assertEquals(33, registry.voices.count { it.engine == "vizipvoice" })
    }

    @Test
    fun theCloneFieldsAreWired() {
        val zip = registry.voices.filter { it.engine == "vizipvoice" }
        assertTrue("every ViZipVoice voice clones", zip.all { it.clone })
        assertTrue("every ViZipVoice voice has a preset",
            zip.all { it.presetIndex != null && it.presetIndex!! in 0..29 })
        assertEquals("30 prompts serve 33 voices", 30, zip.map { it.presetIndex }.toSet().size)
        assertTrue("Piper-Vi is the speed alternative", zip.all { it.fastEngine == "piper-vi" })
    }

    @Test
    fun theRetiredIdsStillResolve() {
        val aliases = registry.voices.flatMap { it.aliases }
        assertEquals("36 legacy ids", 36, aliases.size)
        assertTrue(aliases.all { it.startsWith("vieneu-") })
        for (alias in aliases) {
            val owner = registry.voices.firstOrNull { alias in it.aliases }
            assertNotNull("$alias has an owner", owner)
            assertTrue("$alias belongs to a ViZipVoice voice", owner!!.engine == "vizipvoice")
        }
    }

    @Test
    fun idsUniqueAndNonEmpty() {
        val ids = registry.voices.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.isNotBlank() && ':' in it })
    }

    @Test
    fun defaultsResolveToRealVoices() {
        val defaults = registry.defaults()
        assertEquals(setOf("vi", "en"), defaults.keys)
        for ((lang, id) in defaults) {
            assertNotNull("default for $lang must exist", registry.byId(id))
        }
    }

    @Test
    fun enums() {
        // 11.0: piper-vi is a one-speaker fast engine declared in `engines`
        // (repo, model_path, default_voice) and has no rows in `voices`; its
        // speaker is the solo voice the stand-in and the warm-up fall back to.
        val engines = registry.voices.map { it.engine }.toSet()
        assertEquals(setOf("vizipvoice", "kokoro"), engines)
        assertNotNull("the fast engine has its one speaker", registry.soloVoice("piper-vi"))
        assertEquals("piper-vi:vais1000", registry.soloVoice("piper-vi")!!.id)
        assertTrue("an engine with a catalogue answers from it",
            registry.soloVoice("vizipvoice") == null)
        assertTrue(registry.voices.all { it.gender in setOf("male", "female") })
        assertTrue(registry.voices.all { it.license.isNotBlank() })
        assertTrue(registry.voices.all { it.lang.isNotBlank() })
        // anime layer: ja + zh kokoro voices present
        assertTrue(registry.voices.count { it.lang == "ja" } >= 5)
        assertTrue(registry.voices.count { it.lang == "zh" } >= 8)
    }

    @Test
    fun androidVoiceMappingShape() {
        val sample = registry.voices.first { it.lang == "vi" && it.gender == "female" }
        val features = sample.features()
        assertTrue("gender feature expected", "gender_female" in features)
        assertEquals("vi", sample.locale.language)
        assertEquals("VN", sample.locale.country)
        assertTrue(sample.platformName.contains("vizipvoice"))
        assertTrue(sample.platformName.contains(if (sample.gender == "female") "Nữ" else "Nam"))
        assertTrue(sample.copy(age = "child").platformName.contains("Trẻ em"))
    }
}
