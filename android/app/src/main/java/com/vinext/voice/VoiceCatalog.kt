package com.vinext.voice

import java.text.Normalizer
import java.util.Locale

/**
 * What the voice list shows for one voice. Everything a query is compared
 * with is worked out once, here, so that searching touches no JSON and no
 * accents.
 */
class VoiceCard(val voice: SpeechVoice, val pack: RegistryPack?) {
    private val entry = voice.entry
    val id: String get() = entry.id
    val gender: String? get() = entry.gender
    val region: String? get() = entry.region
    val genre: String? get() = pack?.genre
    val foreign: Boolean = !Router.langMatches("vi", entry.lang)
    val style: String? = entry.style?.let { STYLES[it] ?: it }

    /** Name for people: "Aoki Hikari". */
    val title: String get() = entry.name

    /** Engine badge text on the card: Piper-Vi / ViZipVoice / Kokoro. */
    val engineLabel: String = when (entry.engine) {
        EngineCatalog.PIPER -> "Piper-Vi"
        EngineCatalog.VIZIPVOICE -> "ViZipVoice"
        EngineCatalog.KOKORO -> "Kokoro"
        else -> entry.engine
    }

    /** Voice-pack badge text, null for preset voices (pack name already in details for presets' engine). */
    val packLabel: String? = pack?.title

    /** First letter for the avatar disc. */
    val avatarLetter: String = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"

    /** Avatar hue (0..360): genre first, then engine, so cards are scannable. */
    val avatarHue: Float = avatarHueFor(entry.engine, pack?.genre, gender)

    /** "Nữ · Miền Bắc · loli dễ thương · Loli & Thiếu Nữ Anime". */
    val details: String = listOfNotNull(
        when (gender) {
            "female" -> "Nữ"
            "male" -> "Nam"
            else -> null
        },
        if (foreign) LANGUAGES[entry.lang] ?: entry.lang else REGIONS[region],
        style,
        pack?.title ?: when (entry.engine) {
            EngineCatalog.VIZIPVOICE -> "ViZipVoice · Truyền cảm & Clone"
            EngineCatalog.PIPER -> "Piper-Vi · Siêu tốc"
            else -> "Kokoro"
        },
    ).joinToString(" · ")

    /** Every word with a space in front, without accents. */
    internal val words: String = " " + VoiceFilter.words("$title $details ${entry.lang} ${entry.engine}").joinToString(" ")

    companion object {
        val REGIONS = linkedMapOf("bac" to "Miền Bắc", "trung" to "Miền Trung", "nam" to "Miền Nam")

        /** Deterministic avatar colour per genre/engine (Hạng mục 2). */
        fun avatarHueFor(engine: String, genre: String?, gender: String?): Float {
            val base = when (genre) {
                "anime" -> 330f
                "xianxia", "wuxia" -> 270f
                "system" -> 190f
                "monster" -> 145f
                else -> when (engine) {
                    EngineCatalog.VIZIPVOICE -> 172f
                    EngineCatalog.PIPER -> 212f
                    EngineCatalog.KOKORO -> 36f
                    else -> 200f
                }
            }
            return if (gender == "male") (base + 12f) % 360f else base
        }

        private val LANGUAGES = mapOf(
            "en-US" to "Tiếng Anh (Mỹ)", "en-GB" to "Tiếng Anh (Anh)", "ja" to "Tiếng Nhật",
            "zh" to "Tiếng Trung", "es" to "Tiếng Tây Ban Nha", "fr" to "Tiếng Pháp",
            "hi" to "Tiếng Hindi", "it" to "Tiếng Ý", "pt-BR" to "Tiếng Bồ Đào Nha (Brazil)",
        )

        /** Styles of the preset voices; the packs' are readable already. */
        private val STYLES = mapOf(
            "tu_nhien" to "tự nhiên", "doc_truyen" to "đọc truyện", "tin_tuc" to "tin tức",
        )
    }
}

/**
 * All conditions at once: what is set must hold. Several chips of one kind
 * widen the choice (Anime + Quái vật shows both), different kinds narrow it
 * (Nữ + Anime).
 *
 * Three ways to search 1090 voices were compared (BlackSwanTest, desktop JVM):
 *  - folding the accents of every voice for every key press: about 6 ms,
 *  - an index from word to voices: 0.06 ms,
 *  - one scan over text folded beforehand: 0.04 ms. This one is used; there is
 *    nothing to keep up to date either.
 */
data class VoiceFilter(
    val query: String = "",
    val chips: Set<Chip> = emptySet(),
    val region: String? = null,
    val style: String? = null,
    val pack: String? = null,
) {
    /** The quick filters; "Tất cả" is none of them. */
    enum class Chip(private val group: Int, val matches: (VoiceCard) -> Boolean) {
        MALE(0, { it.gender == "male" }),
        FEMALE(0, { it.gender == "female" }),
        ANIME(1, { it.genre == "anime" }),
        XIANXIA(1, { it.genre == "xianxia" || it.genre == "wuxia" }),
        SYSTEM(1, { it.genre == "system" }),
        MONSTER(1, { it.genre == "monster" }),
        FOREIGN(1, { it.foreign });

        internal fun sameKind(other: Chip) = group == other.group
    }

    fun toggle(chip: Chip): VoiceFilter = copy(chips = if (chip in chips) chips - chip else chips + chip)

    /** Active conditions, for the Filter button badge (0 hides the badge). */
    fun activeCount(): Int =
        chips.size + (if (region != null) 1 else 0) + (if (style != null) 1 else 0) + (if (pack != null) 1 else 0)

    /** In the order of [cards]. A query word matches the start of a word. */
    fun apply(cards: List<VoiceCard>): List<VoiceCard> {
        val wanted = words(query.take(MAX_QUERY)).map { " $it" }
        val kinds = chips.groupBy { a -> Chip.values().first { it.sameKind(a) } }.values.toList()
        return cards.filter { card ->
            kinds.all { kind -> kind.any { it.matches(card) } } &&
                (region == null || card.region == region) &&
                (style == null || card.style == style) &&
                (pack == null || card.pack?.id == pack) &&
                wanted.all { it in card.words }
        }
    }

    companion object {
        private val MARKS = Regex("\\p{Mn}+")
        private val OTHER = Regex("[^\\p{L}\\p{N}]+")

        /** More is not a search, and pasting a chapter must not freeze the list. */
        private const val MAX_QUERY = 100

        /** Lower-case words without accents: "Lão tổ" and "lao to" are the same. */
        fun words(text: String): List<String> {
            val plain = Normalizer.normalize(text, Normalizer.Form.NFD)
                .replace(MARKS, "").replace('đ', 'd').replace('Đ', 'D').lowercase(Locale.ROOT)
            return plain.split(OTHER).filter { it.isNotEmpty() }
        }
    }
}
