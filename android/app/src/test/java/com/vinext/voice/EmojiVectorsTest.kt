package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Emoji/kaomoji preprocessor parity: `Chunker.preprocessEmojis` +
 * `Chunker.isSpeakable` must reproduce `scripts/vi_text.py::prepare_text`
 * on every golden case (vectors/emoji_vectors.json, generated from the
 * Python reference) — disaster 1 on the Kotlin side.
 */
class EmojiVectorsTest {

    @Test
    fun vectorsAgreeWithPythonPreprocessor() {
        val cases = TestIo.resourceJsonArray("vectors/emoji_vectors.json")
        assertTrue(cases.length() > 0)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val input = c.getString("in")
            val expectedOut = c.getString("out")
            val expectedSpeakable = c.getBoolean("speakable")

            val (out, speakable) = Chunker.prepareText(input)
            assertEquals("out, case $i", expectedOut, out)
            assertEquals("speakable, case $i", expectedSpeakable, speakable)
        }
    }

    @Test
    fun stormInputMapsAndCleans() {
        val storm = (
            "😂🤣😭💢 (╯°□°）╯︵ ┻━┻ ***===~~~ T_T \n" +
                "Tôi rất vui và hạnh phúc.\n"
            )
        val (out, speakable) = Chunker.prepareText(storm)
        org.junit.Assert.assertTrue(speakable)
        org.junit.Assert.assertTrue(out.contains("[cười]"))
        org.junit.Assert.assertTrue(out.contains("[khóc nhẹ]"))
        org.junit.Assert.assertTrue(!out.contains("┻"))
        org.junit.Assert.assertTrue(!out.contains("***"))
        org.junit.Assert.assertTrue(out.contains("hạnh phúc"))
    }

    @Test
    fun emojiOnlyLineIsNotSpeakable() {
        val (out, speakable) = Chunker.prepareText("😂🤣😭💢")
        org.junit.Assert.assertFalse(speakable)
        // tags remain in the cleaned text but carry no words
        org.junit.Assert.assertTrue(out.contains("[cười]"))
    }

    private fun assertTrue(cond: Boolean) = org.junit.Assert.assertTrue(cond)
}
