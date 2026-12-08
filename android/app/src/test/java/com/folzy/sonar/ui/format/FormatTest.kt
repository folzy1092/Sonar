package com.folzy.sonar.ui.format

import com.folzy.sonar.core.i18n.Lang
import org.junit.Test
import kotlin.test.assertEquals

class FormatTest {
    private val noDictionary: (String) -> String = { it }
    private val english: (String) -> String = { key -> if (key == "трек|трека|треков") "track|tracks" else key }
    private val polish: (String) -> String = { key -> if (key == "трек|трека|треков") "utwór|utwory|utworów" else key }

    private fun tracks(n: Int, lang: Lang, translate: (String) -> String) =
        Plural.choose(n, "трек", "трека", "треков", lang, translate)

    @Test
    fun `russian plural picks one few many`() {
        assertEquals("трек", tracks(1, Lang.Ru, noDictionary))
        assertEquals("трек", tracks(21, Lang.Ru, noDictionary))
        assertEquals("трека", tracks(2, Lang.Ru, noDictionary))
        assertEquals("трека", tracks(34, Lang.Ru, noDictionary))
        assertEquals("треков", tracks(5, Lang.Ru, noDictionary))
        assertEquals("треков", tracks(11, Lang.Ru, noDictionary))
        assertEquals("треков", tracks(14, Lang.Ru, noDictionary))
        assertEquals("треков", tracks(0, Lang.Ru, noDictionary))
        assertEquals("треков", tracks(112, Lang.Ru, noDictionary))
    }

    @Test
    fun `two form dictionaries use singular only for one`() {
        assertEquals("track", tracks(1, Lang.En, english))
        assertEquals("tracks", tracks(0, Lang.En, english))
        assertEquals("tracks", tracks(21, Lang.En, english))
    }

    @Test
    fun `polish uses its own rule`() {
        assertEquals("utwór", tracks(1, Lang.Pl, polish))
        assertEquals("utwory", tracks(3, Lang.Pl, polish))
        assertEquals("utworów", tracks(12, Lang.Pl, polish))
        assertEquals("utworów", tracks(5, Lang.Pl, polish))
        assertEquals("utwory", tracks(22, Lang.Pl, polish))
    }

    @Test
    fun `missing translation falls back to the russian form`() {
        assertEquals("трека", tracks(2, Lang.De, noDictionary))
    }

    @Test
    fun `compact number in russian`() {
        assertEquals("999", CompactNumber.format(999, Lang.Ru))
        assertEquals("1,2 тыс.", CompactNumber.format(1234, Lang.Ru))
        assertEquals("109,3 тыс.", CompactNumber.format(109_300, Lang.Ru))
        assertEquals("1 млн", CompactNumber.format(999_999, Lang.Ru))
        assertEquals("2,5 млн", CompactNumber.format(2_500_000, Lang.Ru))
    }

    @Test
    fun `compact number in english and other languages`() {
        assertEquals("109.3K", CompactNumber.format(109_300, Lang.En))
        assertEquals("1M", CompactNumber.format(1_000_000, Lang.En))
        assertEquals("1,5 Mio.", CompactNumber.format(1_500_000, Lang.De))
        assertEquals("-1.5K", CompactNumber.format(-1_500, Lang.En))
        assertEquals("0", CompactNumber.format(0, Lang.En))
    }

    @Test
    fun `compact number in every language of Sonar`() {
        // 109 300 — «тысячи», 1 500 000 — «миллионы»: слово и десятичный разделитель по языку Sonar, не по региону телефона
        val thousands = mapOf(
            Lang.Ru to "109,3 тыс.",
            Lang.En to "109.3K",
            Lang.Uk to "109,3 тис.",
            Lang.Es to "109,3 mil",
            Lang.De to "109,3 Tsd.",
            Lang.Pl to "109,3 tys.",
        )
        val millions = mapOf(
            Lang.Ru to "1,5 млн",
            Lang.En to "1.5M",
            Lang.Uk to "1,5 млн",
            Lang.Es to "1,5 M",
            Lang.De to "1,5 Mio.",
            Lang.Pl to "1,5 mln",
        )
        for (lang in Lang.entries) {
            assertEquals(thousands.getValue(lang), CompactNumber.format(109_300, lang), "тысячи, $lang")
            assertEquals(millions.getValue(lang), CompactNumber.format(1_500_000, lang), "миллионы, $lang")
        }
    }

    @Test
    fun `compact number keeps one digit after the comma at most`() {
        assertEquals("1,2 тыс.", CompactNumber.format(1_234, Lang.Ru))
        assertEquals("1,2 тыс.", CompactNumber.format(1_250, Lang.Ru)) // половина к чётному, как ICU
        assertEquals("1,4 тыс.", CompactNumber.format(1_350, Lang.Ru))
        assertEquals("71,6 тыс.", CompactNumber.format(71_600, Lang.Ru))
    }

    @Test
    fun `duration shows minutes and padded seconds`() {
        assertEquals("0:00", formatDuration(0))
        assertEquals("3:05", formatDuration(185_000))
        assertEquals("72:01", formatDuration(4_321_000))
        assertEquals("0:00", formatDuration(-5))
    }
}
