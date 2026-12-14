package com.folzy.sonar.core.text

// Перезаливы SoundCloud: «АРТИСТ - ТРЕК» в названии у чужого «исполнителя» (docs/TITLE_SPLIT.md). Порт
// `ios/Sonar/Core/Lyrics/TitleSplit.swift` (на ПК — `windows/src-tauri/src/lyrics/title_split.rs`): те же шаблоны, слова и
// порядок вариантов. **Менять во всех местах: iOS, Windows, Android.** Про отличия движка шаблонов (`(?iu)`, явные
// классы вместо `\b` и `\w`) — в `TrackText.kt`. `searchPair` — для Genius (`core/lyrics/LyricsSearch.kt`).

/** Пара «исполнитель — название». */
data class TitlePair(val artist: String, val title: String)

/** Дефис и тире — содержимое `[...]` в шаблонах. */
private const val DASH_SET = """\-\x{2010}\x{2011}\x{2012}\x{2013}\x{2014}\x{2015}\x{2212}"""

private fun dashRegex(pattern: String): Regex = Regex(pattern.replace("{DASH}", DASH_SET))

private val SEPARATOR = dashRegex("""\s+[{DASH}]\s+""")

/**
 * Словарь «артист-дефис»: у этих имён «ИМЯ-трек» без пробелов — тоже разделитель. Порт `DashArtists`.
 * Имена — после нормализации, длинные первыми, чтобы «jay-z» не съел «jay».
 */
class DashArtists(raw: Iterable<String>) {
    val names: List<String>
    private val patterns: List<Regex>

    init {
        val list = mutableListOf<String>()
        for (name in raw.mapNotNull(TitleSplit::normalizeDashName)) if (name !in list) list += name
        names = list.sortedWith(
            Comparator { a, b ->
                val (la, lb) = a.scalars().size to b.scalars().size
                if (la != lb) lb.compareTo(la) else compareScalars(a, b)
            },
        )
        patterns = names.map { name ->
            dashRegex("""(?iu)^\s*(""" + Regex.escape(name) + """)\s*[{DASH}]\s*(\S.*)$""")
        }
    }

    /** Имя есть в словаре: такой человек — артист, а не название (регистр и пробелы не важны). */
    fun knows(name: String): Boolean {
        val n = TitleSplit.fold(name)
        return n.isNotEmpty() && n in names
    }

    /** «cowboyclicker-трек» → «cowboyclicker - трек»; не из словаря — как есть. */
    fun compact(title: String): String {
        for (pattern in patterns) {
            val match = pattern.find(title) ?: continue
            return "${match.groups[1]!!.value} - ${match.groups[2]!!.value}"
        }
        return title
    }

    companion object {
        private val defaultNames = listOf("cowboyclicker")
        val standard = DashArtists(defaultNames)

        /** Нет поля в файле правил — словарь по умолчанию; пустой список — словарь пуст. */
        fun fromLoaded(loaded: List<String>?): DashArtists = loaded?.let(::DashArtists) ?: standard

        private fun compareScalars(a: String, b: String): Int {
            val left = a.scalars()
            val right = b.scalars()
            for (i in 0 until minOf(left.size, right.size)) {
                if (left[i] != right[i]) return left[i].compareTo(right[i])
            }
            return left.size.compareTo(right.size)
        }
    }
}

object TitleSplit {
    const val MAX_VARIANTS = 4
    private const val DASH_NAME_MAX = 40
    private const val CLEAN_ROUNDS = 8
    private const val SWAP_NAME_MAX = 40
    private const val SWAP_WORDS_MAX = 4
    private const val ARTIST_MAX = 60
    private const val ARTIST_WORDS_MAX = 6
    private const val SLASH_PART_MIN = 3
    private const val ALNUM_MIN = 2
    private const val LETTERS_MIN = 2
    private const val COMPACT_PART_MIN = 2

    private val dashChars = setOf('-', '‐', '‑', '‒', '–', '—', '―', '−')

    private val collab = dashRegex("""(?iu)^[+@]|\s+(?:x\+?|\+|×|feat\.?|ft\.?)\s+|,\s""")
    private val leadMarks = dashRegex("""^[\s+@~#*]+""")
    private val trailingGroup = dashRegex("""\s*(?:\([^()]*\)|\[[^\[\]]*\]|\{[^\{\}]*\}|\*\*[^*]*\*\*)\s*$""")
    private val anyStars = dashRegex("""\s*\*\*[^*]*\*\*""")
    private val spacedCompactPattern = dashRegex("""^([^{DASH}]*,[^{DASH}]*)[{DASH}](\S.*)$""")
    private val labelHead = dashRegex("""(?iu)^[\s(\[]*(?:feat|ft|featuring|prod|produced)$WORD_END""")
    private val labelNumber = dashRegex("""^(?:(?:19[5-9]|20[0-3])\d|v\d+)$""")
    private val word = dashRegex("""[\p{L}\p{M}\p{Nd}]+""")

    private val titleTails: List<Regex> = listOf(
        """(?iu)\.(?:mp3|мп3|wav|flac|m4a)\s*$""",
        """(?iu)\s+prod(?:uced)?$WORD_END.*$""",
        """(?iu)\s+p/\S.*$""",
        """(?iu)\s+(?:feat|ft)\.?\s.*$""",
        """(?iu)\s+\+.*$""",
        """(?iu)\s*#\S*(?:\s+#\S*)*\s*$""",
        """(?iu)\s+@\S+\s*$""",
        """(?iu)\s+archive\s*$""",
        """(?iu)\s+\d+\s*(?:й|-й|st|nd|rd|th)?\s*(?:парт|part)[\p{L}\p{N}_]*\s*$""",
        """(?iu)\s+tiktok\s+remix\s*$""",
        """(?iu)\s+(?:speed(?:ed)?|sped|slowed|nightcore)(?:\s+(?:up|down|x\s+mix|mix|\+\s*reverb|and\s+reverb))*\s*$""",
    ).map(::dashRegex)

    private val leadTags = setOf(
        "remix", "official", "new", "exclusive", "unreleased", "leak", "leaked", "snippet", "preview", "premiere", "free",
        "mashup", "full", "tiktok remix",
    )

    private val labelWords = setOf(
        "live", "edition", "remaster", "remastered", "remasters", "remix", "rmx", "edit", "edited", "radio", "acoustic",
        "version", "ver", "instrumental", "demo", "slowed", "sped", "speed", "up", "down", "nightcore", "reverb", "reverbed",
        "mix", "extended", "original", "deluxe", "bonus", "mono", "stereo", "explicit", "clean", "reprise", "unplugged",
        "session", "sessions", "cover", "official", "audio", "video", "lyric", "lyrics", "hq", "hd", "and", "x", "mixed",
        "bass", "boosted", "ремикс", "ремастер", "ремастеринг", "слоуд", "слоу", "замедленная", "замедленный", "ускоренная",
        "ускоренный", "версия", "акустика", "акустическая", "живое", "лайв", "инструментал", "демо", "оригинал", "радио",
        "эдит", "спид", "ап", "найткор", "реверб", "микс", "и",
    )

    /** `Known` — обратный порядок по словарю: справа имя из словаря («wings - onda andar»), оно артист всегда. */
    private enum class Kind { Split, Swap, Known }

    private data class Variant(val artist: String, val title: String, val kind: Kind)

    // region мелочи

    private fun length(text: String): Int = text.scalars().size

    private fun wordCount(text: String): Int = text.splitWhitespace().size

    /** Пробелы схлопнуты, нижний регистр — для сравнения имён. */
    fun fold(text: String): String = text.splitWhitespace().joinToString(" ").lowercase()

    private fun letters(text: String): Int = text.scalars().count { Character.isAlphabetic(it) }

    /** Строка из словаря «артист-дефис» → имя для сравнения, мусор — null. */
    fun normalizeDashName(raw: String): String? {
        val text = raw.trimmedText()
        if (text.any { it == '\n' || it == '\r' }) return null
        val name = fold(text.trimStart { it == '@' })
        val alnum = name.scalars().count(TrackText::isAlphanumeric)
        return if (alnum >= ALNUM_MIN && length(name) <= DASH_NAME_MAX) name else null
    }

    /** Пометка вместо названия: «Live», «2011 Remaster», «Radio Edit», «feat. X», «Слоуд». */
    fun isLabel(text: String): Boolean {
        val lowered = text.lowercase().replace("(ed)", "ed")
        if (labelHead.containsMatchIn(lowered)) return true
        val words = word.findAll(lowered).map { it.value }.toList()
        return words.isNotEmpty() && words.all { it in labelWords || labelNumber.containsMatchIn(it) }
    }

    private fun stripLabelTail(text: String): String {
        val last = SEPARATOR.findAll(text).lastOrNull()?.range ?: return text
        val tail = text.substring(last.last + 1)
        return if (isLabel(tail)) text.substring(0, last.first) else text
    }

    /** Чистка не может оставить пустоту — тогда прежнее. */
    private fun keep(before: String, after: String): String = after.trimmedText().ifEmpty { before }

    private fun trimEdges(text: String): String = text.trim { it.isWhitespace() || it in dashChars }

    // endregion

    /** Название без хвостов SoundCloud: «(prod. …)», «.mp3», «#2016», «slowed + reverb», «- Radio Edit». */
    fun cleanTitle(title: String): String {
        val original = title.trimmedText()
        var current = original
        repeat(CLEAN_ROUNDS) {
            var next = keep(current, anyStars.replaceAllLiteral(current, ""))
            next = keep(next, trailingGroup.replaceFirstLiteral(next))
            for (tail in titleTails) next = keep(next, tail.replaceFirstLiteral(next))
            next = keep(next, stripLabelTail(next))
            next = keep(next, trimEdges(next))
            if (next == current) return current.ifEmpty { original }
            current = next
        }
        return current.ifEmpty { original }
    }

    /** Имя без «+», «@», «(…)» спереди и сзади; «ШИПЫ/ONDA ANDAR» → «ШИПЫ». */
    fun cleanArtist(raw: String): String {
        val name = raw.trimmedText()
        var result = keep(name, leadMarks.replaceFirstLiteral(name))
        result = keep(result, trailingGroup.replaceFirstLiteral(result))
        if ('/' in result) {
            val parts = result.split("/").map { it.trimmedText() }
            if (parts.all { length(it) >= SLASH_PART_MIN }) result = parts[0]
        }
        return keep(result, leadMarks.replaceFirstLiteral(result))
    }

    private fun looksLikeArtist(name: String): Boolean =
        name.isNotEmpty() && length(name) <= ARTIST_MAX && wordCount(name) <= ARTIST_WORDS_MAX &&
            name.scalars().any(TrackText::isAlphanumeric)

    private fun isUploader(name: String, uploader: String): Boolean =
        fold(name) == uploader || fold(TrackText.firstArtist(name)) == uploader

    private fun usable(name: String, track: String): Boolean {
        val clean = cleanTitle(track)
        return letters(name) >= LETTERS_MIN && letters(clean) >= LETTERS_MIN && !isLabel(track) && !isLabel(clean)
    }

    /** «A, B-трек» → «A, B - трек»: дефис без пробелов после списка через запятую. */
    private fun spacedCompact(title: String): String {
        if (SEPARATOR.containsMatchIn(title)) return title
        val groups = spacedCompactPattern.find(title)?.groups ?: return title
        val left = groups[1]!!.value.trimmedText()
        val parts = left.split(",").map { it.trimmedText() }
        if (parts.size < 2 || !parts.all { length(it) >= COMPACT_PART_MIN }) return title
        return "$left - ${groups[2]!!.value}"
    }

    /** «REMIX - АРТИСТ - ТРЕК» → «АРТИСТ - ТРЕК»; заодно где разделители. */
    private fun dropLeadTags(title: String): Pair<String, List<IntRange>> {
        var work = title
        while (true) {
            val spans = SEPARATOR.findAll(work).map { it.range }.toList()
            if (spans.size >= 2 && fold(work.substring(0, spans[0].first)) in leadTags) {
                work = work.substring(spans[0].last + 1)
                continue
            }
            return work to spans
        }
    }

    /** Имя — артист из словаря: целиком или первый из «A & B». */
    private fun isKnown(name: String, dash: DashArtists): Boolean =
        dash.knows(name) || dash.knows(TrackText.firstArtist(name))

    /**
     * «ТРЕК - АРТИСТ»: только если справа залививший или имя из словаря, либо слева явный мусор названия.
     * Слева залививший или имя из словаря — слева артист, разворота нет. Второе значение — уверенно первой.
     */
    private fun swapVariant(artist: String, uploader: String, left: String, right: String, dash: DashArtists): Pair<Variant, Boolean>? {
        if (isUploader(left, uploader) || collab.containsMatchIn(left) || isLabel(right) || isKnown(cleanArtist(left), dash)) return null
        var who = cleanArtist(cleanTitle(right))
        val byUploader = isUploader(who, uploader)
        val known = isKnown(who, dash)
        val marked = cleanTitle(left) != left
        val fits = looksLikeArtist(who) && length(who) <= SWAP_NAME_MAX && wordCount(who) <= SWAP_WORDS_MAX
        if (!fits || !(byUploader || known || marked)) return null
        if (byUploader) who = artist
        val track = cleanTitle(left)
        return if (usable(who, track)) Variant(who, track, if (known) Kind.Known else Kind.Swap) to (byUploader || known) else null
    }

    private fun collect(rawArtist: String, rawTitle: String, dash: DashArtists): List<Variant> {
        val artist = rawArtist.trimmedText()
        val title = rawTitle.trimmedText()
        val (work, spans) = dropLeadTags(spacedCompact(dash.compact(title)))
        val first = spans.firstOrNull() ?: return emptyList()
        val last = spans.last()
        val uploader = fold(artist)
        val raw = mutableListOf<Variant>()
        val clean = mutableListOf<Variant>()
        val swapped = mutableListOf<Variant>()
        var swappedFirst = false
        val cuts = if (first == last) listOf(first) else listOf(first, last)
        for (cut in cuts) {
            val left = work.substring(0, cut.first).trimmedText()
            val right = work.substring(cut.last + 1).trimmedText()
            if (left.isEmpty() || right.isEmpty() || isLabel(left)) continue
            val who = if (fold(left) == uploader) artist else cleanArtist(left)
            if (looksLikeArtist(who) && usable(who, right)) {
                val tidy = cleanTitle(right)
                if (tidy != right) clean += Variant(who, tidy, Kind.Split)
                raw += Variant(who, right, Kind.Split)
            }
            if (spans.size == 1) {
                swapVariant(artist, uploader, left, right, dash)?.let { (pair, sure) ->
                    swappedFirst = swappedFirst || sure
                    swapped += pair
                }
            }
        }
        val ordered = if (swappedFirst) swapped + raw + clean else raw + clean + swapped
        val seen = mutableSetOf(fold(artist) to fold(title))
        return ordered.filter { seen.add(fold(it.artist) to fold(it.title)) }
    }

    /** Одна пара для Genius: настоящий артист и чистое название, нет уверенности — исходная. */
    fun searchPair(artist: String, title: String, dash: DashArtists = DashArtists.standard): TitlePair {
        val original = TitlePair(artist, title)
        val best = collect(artist, title, dash).firstOrNull() ?: return original
        if (best.kind == Kind.Swap && fold(best.artist) != fold(artist)) return original
        return TitlePair(best.artist, cleanTitle(best.title))
    }

    /** До четырёх пар «настоящий артист — название» по названию перезалива, лучшая первой; без исходной пары. */
    fun reuploadVariants(artist: String, title: String, dash: DashArtists = DashArtists.standard): List<TitlePair> =
        collect(artist, title, dash).take(MAX_VARIANTS).map { TitlePair(it.artist, it.title) }
}
