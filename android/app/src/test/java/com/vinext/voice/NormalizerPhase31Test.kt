package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Normalizer status: HONEST PENDING test for phase 3.1.
 *
 * vectors/normalizer_vectors.json holds 30 golden inputs/outputs from
 * sea-g2p's Normalizer (numbers, dates, times, currency -> Vietnamese words).
 * The Kotlin service does NOT normalize yet (Chunker.normalize is
 * whitespace-only), so this test:
 *
 *   1. pins the golden file and its note (so the port has its target), and
 *   2. asserts the CURRENT passthrough behavior — if a future commit ports
 *      the normalizer, this test is expected to be rewritten to compare
 *      against `expect` (that flip is the phase 3.1 gate).
 *
 * skipped_unavailable never counts as pass: this runs and asserts the
 * current state; it does not skip.
 */
class NormalizerPhase31Test {

    @Test
    fun goldenFileIsPinned() {
        val v = TestIo.resourceJson("vectors/normalizer_vectors.json")
        assertEquals("vinext-voice.vectors/1", v.getString("schema"))
        assertEquals("normalizer", v.getString("kind"))
        assertTrue(v.getString("note").contains("phase 3.1"))
        val cases = v.getJSONArray("cases")
        assertEquals(30, cases.length())
        // The goldens are real sea expansions (not echoes of the input).
        val first = cases.getJSONObject(0)
        assertNotEquals(first.getString("text"), first.getString("expect"))
        assertTrue(first.getString("expect").contains("mười lăm"))
    }

    @Test
    fun currentBehaviorIsWhitespaceOnlyPassthrough() {
        // What the pipeline does TODAY: whitespace collapse, no expansion.
        val raw = "Số 15/12/2026 lúc 14:30."
        assertEquals(raw, Chunker.normalize(raw))
        assertEquals("Tổng cộng 1.500.000đ.", Chunker.normalize("  Tổng cộng 1.500.000đ. "))
    }
}
