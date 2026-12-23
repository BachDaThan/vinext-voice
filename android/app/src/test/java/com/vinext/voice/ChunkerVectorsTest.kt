package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chunker parity: Chunker.kt must reproduce `scripts/vi_text.py::chunk_text`
 * on every case in vectors/chunk_vectors.json (25 cases), including the
 * join invariant `" ".join(chunks) == normalize(text)`.
 */
class ChunkerVectorsTest {

    @Test
    fun vectorsAgreeWithPythonChunker() {
        val cases = TestIo.resourceJson("vectors/chunk_vectors.json").getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val text = c.getString("text")
            val limit = c.getInt("limit")
            val expected = c.getJSONArray("expect")
            val expectedList = (0 until expected.length()).map { expected.getString(it) }

            val got = Chunker.chunkText(text, limit)
            assertEquals("case $i text=${text.take(40)}", expectedList, got)

            // Invariant from the Python test suite.
            if (expectedList.all { it.length <= limit }) {
                assertEquals(
                    "join invariant, case $i",
                    Chunker.normalize(text),
                    got.joinToString(" "),
                )
            }
        }
    }

    @Test
    fun limitGuard() {
        try {
            Chunker.chunkText("xin chào", limit = 8)
            throw AssertionError("expected IllegalArgumentException for limit < 16")
        } catch (_: IllegalArgumentException) {
            // expected — same contract as Python ValueError
        }
    }

    @Test
    fun emptyAndWhitespace() {
        assertTrue(Chunker.chunkText("").isEmpty())
        assertTrue(Chunker.chunkText("   \n\t ").isEmpty())
        assertEquals("a b", Chunker.normalize(" a \n b "))
    }
}
