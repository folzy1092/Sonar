package com.folzy.sonar.core.text

// Названия и исполнители: очистка от мусора SoundCloud, сравнение — порт `ios/Sonar/Core/Text/TrackText.swift`
// (на ПК — `windows/src-tauri/src/lyrics/mod.rs`, «названия и исполнители»). Ими пользуется сопоставление трека
// с другим сервисом (`providers/Matching.kt`). **Менять во всех местах: iOS, Windows, Android.**
// Шаблоны — те же, что в Swift. Отличия только от движка: `(?i)` у нас `(?iu)` (регистр кириллицы), а `\b` и `\w` (в
// Java — только ASCII) заменены явными классами букв и цифр, чтобы на JVM и в Android поведение совпадало.

internal const val WORD_START = """(?<![\p{L}\p{N}_])"""
internal const val WORD_END = """(?![\p{L}\p{N}_])"""

/** Замена всех совпадений строкой как есть (без `$1` и `\`). */
internal fun Regex.replaceAllLiteral(text: String, literal: String): String = replace(text) { literal }

/** Замена первого совпадения строкой как есть; нет совпадения — строка без изменений. */
internal fun Regex.replaceFirstLiteral(text: String, literal: String = ""): String {
    val match = find(text) ?: return text
    return text.substring(0, match.range.first) + literal + text.substring(match.range.last + 1)
}

/** Группа 1 каждого совпадения (группа, которой не нашлось, пропускается). */
internal fun Regex.captures(text: String): List<String> = findAll(text).mapNotNull { it.groups[1]?.value }.toList()

/** Кодовые точки строки (в Swift — `unicodeScalars`). */
internal fun String.scalars(): IntArray = IntArray(codePointCount(0, length)).also { out ->
    var index = 0
    var position = 0
    while (position < length) {
        val point = codePointAt(position)
        out[index++] = point
        position += Character.charCount(point)
    }
}

/** Куски между пробельными символами, без пустых (`split(whereSeparator: isWhitespace)` в Swift). */
internal fun String.splitWhitespace(): List<String> {
    val out = mutableListOf<String>()
    val current = StringBuilder()
    for (ch in this) {
        if (ch.isWhitespace()) {
            if (current.isNotEmpty()) out += current.toString().also { current.clear() }
        } else {
            current.append(ch)
        }
    }
    if (current.isNotEmpty()) out += current.toString()
    return out
}

internal fun String.trimmedText(): String = trim { it.isWhitespace() }

/** «Название без мусора»: ключевые слова, ядро без фитов и фиты. */
data class KeywordTitle(val keywords: String, val core: String, val feats: List<String>)

object TrackText {
    /** «(prod. …)», «[Official Video]», «feat. …» мешают найти трек. */
    private val titleNoise =
        Regex("""(?iu)\s*[(\[][^)\]]*(?:prod|feat|ft\.|official|video|audio|lyric|remaster)[^)\]]*[)\]]|\s+(?:feat|ft)\.?\s.*$""")

    /** «A, B», «A & B», «A x B», «A feat. B», «A и B» — несколько артистов. */
    private val artistSplit = Regex("""(?iu)\s*,\s*|\s+(?:&|feat\.?|ft\.?|x\+?|\+|×|и|and|with|w/)\s+""")
    private val anyBrackets = Regex("""\s*[(\[][^)\]]*[)\]]""")
    private val featCredit = Regex("""(?iu)${WORD_START}(?:feat|ft)$WORD_END\.?\s+([^()\[\],&+]+)""")
    private val featSplit = Regex("""(?iu)\s+(?:\+|&|w/|feat\.?|ft\.?)\s*""")
    private val featHead = Regex("""(?iu)^(?:\+|&|w/|feat\.?|ft\.?)\s*(\S+)\s+""")
    private val emoticon = Regex("""^(?:[:;=8][-'^]?[()\[\]DdPpOo3|/*]+|<3+|x[Dd]+|\^[_.-]?\^|T_T)$""")
    private val markers = listOf("+", "&", "w/")

    fun cleanTitle(title: String): String = titleNoise.replaceAllLiteral(title, "").trimmedText()

    /** Первый артист из «A, B» / «A & B». */
    fun firstArtist(artist: String): String = artistSplit.split(artist).first().trimmedText()

    /** «Big Baby Tape, Kizaru» → [«Big Baby Tape, Kizaru», «Big Baby Tape»]: в lrclib чаще только первый. */
    fun artistVariants(artist: String): List<String> {
        val whole = artist.trimmedText()
        val first = firstArtist(artist)
        val out = mutableListOf(whole)
        if (first.isNotEmpty() && first != whole) out += first
        return out.filter { it.isNotEmpty() }
    }

    private fun isPictograph(point: Int): Boolean =
        point in 0x1F000..0x1FAFF || point in 0x2190..0x2BFF || point in 0x2600..0x27BF || point == 0xFE0F || point == 0x200D

    /** Как `char::is_alphanumeric` в Rust: буква (Alphabetic) или цифра (Numeric). */
    fun isAlphanumeric(point: Int): Boolean =
        Character.isAlphabetic(point) || when (Character.getType(point).toByte()) {
            Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
            else -> false
        }

    private fun hasAlphanumeric(word: String): Boolean = word.scalars().any(::isAlphanumeric)

    /**
     * Название без мусора SoundCloud: (ключевые слова, ядро без фитов, фиты).
     * «+ elox1m PAGER =( #2016» → («elox1m PAGER», «PAGER», [«elox1m»]).
     */
    fun keywordTitle(title: String): KeywordTitle {
        val feats = featCredit.captures(title).map { it.trimmedText() }.filter { it.isNotEmpty() }.toMutableList()
        val plain = StringBuilder()
        for (point in anyBrackets.replaceAllLiteral(title, " ").scalars()) {
            plain.appendCodePoint(if (isPictograph(point)) ' '.code else point)
        }
        val cleaned = titleNoise.replaceAllLiteral(plain.toString(), " ")
        val words = cleaned.splitWhitespace()
            .filter { !it.startsWith("#") && !it.startsWith("@") && !emoticon.containsMatchIn(it) }
            .filter { hasAlphanumeric(it) || it in markers }
        val text = words.joinToString(" ")
        var core = text
        featHead.find(text)?.let { head ->
            feats += head.groups[1]!!.value
            core = text.substring(head.range.last + 1)
        }
        val parts = featSplit.split(core)
        if (parts.size > 1 && parts[0].trimmedText().isNotEmpty()) {
            feats += parts.drop(1).map { it.trimmedText() }.filter { it.isNotEmpty() }
            core = parts[0]
        }
        core = core.trim { it == '+' || it == '&' || it.isWhitespace() }
        val keywords = words.filter { it !in markers }.joinToString(" ")
        return KeywordTitle(keywords, core, feats)
    }

    /** Для сравнения: нижний регистр, без знаков, ё → е. */
    fun norm(text: String): String {
        val out = StringBuilder()
        for (point in text.lowercase().replace("ё", "е").scalars()) {
            if (isAlphanumeric(point)) out.appendCodePoint(point)
        }
        return out.toString()
    }

    /** Похожесть строк 0…1 (как difflib.ratio: 2·совпадения / сумма длин, через LCS). */
    fun similarity(left: String, right: String): Double {
        val a = left.scalars()
        val b = right.scalars()
        if (a.isEmpty() && b.isEmpty()) return 1.0
        var previous = IntArray(b.size + 1)
        for (x in a) {
            val current = IntArray(b.size + 1)
            for (j in b.indices) {
                current[j + 1] = if (x == b[j]) previous[j] + 1 else maxOf(previous[j + 1], current[j])
            }
            previous = current
        }
        return 2.0 * previous[b.size] / (a.size + b.size)
    }
}
