package com.vinext.voice

/**
 * Turns raw text into the units the synthesizer renders: normalized chunks of
 * at most [MAX_CHARS] characters plus the pause that follows each one.
 *
 * Same order and limits as the VieNeu SDK (`normalize_to_chunks_v3_with_gaps`):
 * split into sentences first, normalize each, then pack by normalized length.
 * ViZipVoice is a non-autoregressive flow matcher, so a chunk is one decoder
 * pass; chunks stay short so a pause never waits for a whole paragraph.
 */
object SpeechPlan {

    const val MAX_CHARS = 140

    /** A lone 1-2 word chunk is unstable for the model; merge it. */
    private const val MIN_CHARS = 20

    /** Longer opening chunks are cut so that the first sound comes sooner. */
    private const val FIRST_CHUNK_CHARS = 70

    enum class Gap(val seconds: Double) { NONE(0.0), MINOR(0.30), SENTENCE(0.50), PARAGRAPH(0.70) }

    data class Chunk(val text: String, val gapAfter: Gap)

    private val PARAGRAPHS = Regex("[\\r\\n]+")
    private val BREAK = Regex("[.,!?] ")

    fun of(raw: String, pronunciation: Pronunciation? = null): List<Chunk> {
        val (cleaned, speakable) = Chunker.prepareText(asciiDigits(raw))
        if (!speakable) return emptyList()
        val paragraphs = PARAGRAPHS.split(cleaned).map { para ->
            val expanded = ViNormalizer.expandAbbreviations(pronunciation?.expand(para) ?: para)
            pack(
                Chunker.sentences(Chunker.normalize(expanded))
                    .map { ViNormalizer.normalize(it) }
                    .filter { it.isNotEmpty() },
            ).map(::closeSentence)
        }.filter { it.isNotEmpty() }

        val texts = ArrayList<String>()
        val gaps = ArrayList<Gap>()
        for ((i, para) in paragraphs.withIndex()) {
            for ((j, chunk) in para.withIndex()) {
                texts += chunk
                gaps += when {
                    j < para.lastIndex -> gapFor(chunk)
                    i < paragraphs.lastIndex -> Gap.PARAGRAPH
                    else -> Gap.NONE
                }
            }
        }
        mergeShort(texts, gaps)
        splitOpening(texts, gaps)
        return texts.indices.map { Chunk(texts[it], gaps[it]) }
    }

    private fun pack(sentences: List<String>): List<String> {
        val out = ArrayList<String>()
        var cur = ""
        for (piece in sentences.flatMap { Chunker.chunkText(it, MAX_CHARS) }) {
            val joined = if (cur.isEmpty()) piece else "$cur $piece"
            if (joined.length <= MAX_CHARS) {
                cur = joined
            } else {
                if (cur.isNotEmpty()) out += cur
                cur = piece
            }
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** sea-g2p `punc_norm`: under 5 words always ends in "."; else ensure a mark. */
    private fun closeSentence(chunk: String): String = when {
        chunk.split(' ').size < 5 -> chunk.trimEnd('.', ',', '!', '?', ' ') + "."
        chunk.last() in ".,!?" -> chunk
        else -> "$chunk."
    }

    private fun gapFor(chunk: String) = if (chunk.last() in ".!?") Gap.SENTENCE else Gap.MINOR

    private fun mergeShort(texts: MutableList<String>, gaps: MutableList<Gap>) {
        while (texts.size > 1) {
            val i = texts.indices.minByOrNull { texts[it].length } ?: return
            if (texts[i].length >= MIN_CHARS) return
            // Prefer the neighbour that is not across a paragraph break.
            val left = i == texts.lastIndex ||
                (i > 0 && gaps[i] == Gap.PARAGRAPH && gaps[i - 1] != Gap.PARAGRAPH)
            val a = if (left) i - 1 else i
            texts[a] = "${texts[a]} ${texts.removeAt(a + 1)}"
            gaps.removeAt(a)
        }
    }

    /** Cut a long opening chunk, but only at punctuation: never mid-phrase. */
    private fun splitOpening(texts: MutableList<String>, gaps: MutableList<Gap>) {
        val first = texts.firstOrNull() ?: return
        if (first.length <= FIRST_CHUNK_CHARS) return
        val cut = BREAK.findAll(first).map { it.range.first }
            .lastOrNull { it + 1 in MIN_CHARS..FIRST_CHUNK_CHARS } ?: return
        val head = first.substring(0, cut + 1)
        val tail = first.substring(cut + 2)
        if (tail.length < MIN_CHARS) return
        texts[0] = head
        texts.add(1, tail)
        gaps.add(0, gapFor(head))
    }
}
