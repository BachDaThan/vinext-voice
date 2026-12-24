package com.vinext.voice.g2p

/**
 * Pronounces words that are in no dictionary, from the letters around each
 * letter. The table comes from scripts/letter_to_sound.py.
 */
class LetterToSound(private val contexts: SortedLines) {

    /** [word] in lowercase a-z. */
    fun convert(word: String): String {
        val out = StringBuilder()
        for (i in word.indices) {
            val context = StringBuilder().append(word[i])
            var d = 1
            while (context.length < REACH) {
                context.append(word.getOrElse(i + d) { '#' }).append(word.getOrElse(i - d) { '#' })
                d++
            }
            for (n in REACH downTo 1) {
                out.append(contexts[context.substring(0, n)] ?: continue)
                break
            }
        }
        val main = out.indexOf('ˈ')
        for (i in main + 1 until out.length) if (main >= 0 && out[i] == 'ˈ') out[i] = 'ˌ'
        return out.toString()
    }

    private companion object {
        const val REACH = 9
    }
}
