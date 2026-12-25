package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Field regression (Galaxy A71 logcat): the framework's synthesis-params
 * Bundle mixes types — `rate`/`pitch` arrive as Integer, `audioAttributes`
 * as an AudioAttributes object — and `bundle.getString()` logs a
 * ClassCastException per key on every utterance. [stringParams] reads
 * values type-checked instead.
 *
 * The Bundle itself is Android-only, so the conversion is tested through
 * its injected getter with the same shapes the framework produces.
 */
class VinextSnapshotTest {

    /** Stand-in for android.media.AudioAttributes (a non-String, non-Number). */
    private class FakeAudioAttributes {
        override fun toString(): String = "audioAttributes-object"
    }

    @Test
    fun stringsPassThroughNumbersRenderOthersSkipped() {
        val backing = mapOf<String, Any?>(
            "fx" to "reverb",
            "rate" to 100,
            "pitch" to 85,
            "gain" to 1.5,
            "autocast" to "true",
            "audioAttributes" to FakeAudioAttributes(),
            "nothing" to null,
        )
        val params = stringParams(backing.keys) { backing[it] }
        assertEquals("reverb", params["fx"])
        assertEquals("100", params["rate"])
        assertEquals("85", params["pitch"])
        assertEquals("1.5", params["gain"])
        assertEquals("true", params["autocast"])
        assertFalse("AudioAttributes must be skipped, not stringified", params.containsKey("audioAttributes"))
        assertFalse(params.containsKey("nothing"))
        assertEquals(5, params.size)
    }

    @Test
    fun throwingGetterSkipsOnlyThatKey() {
        val backing = mapOf<String, Any?>("fx" to "radio", "boom" to "x")
        val params = stringParams(backing.keys) { key ->
            if (key == "boom") throw ClassCastException("hostile bundle")
            backing[key]
        }
        assertEquals(mapOf("fx" to "radio"), params)
    }

    @Test
    fun emptyKeysGiveEmptyParams() {
        assertEquals(emptyMap<String, String>(), stringParams(emptyList()) { "unused" })
    }
}
