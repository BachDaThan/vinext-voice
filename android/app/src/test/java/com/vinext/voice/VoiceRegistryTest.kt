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
        assertEquals(90, registry.voices.size)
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
        val engines = registry.voices.map { it.engine }.toSet()
        assertEquals(setOf("vieneu-turbo", "vieneu-nano", "kokoro"), engines)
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
        assertTrue(sample.platformName.contains("vieneu"))
        assertTrue(sample.platformName.contains(if (sample.gender == "female") "Nữ" else "Nam"))
        assertTrue(sample.copy(age = "child").platformName.contains("Trẻ em"))
    }
}
