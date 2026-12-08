package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.text.WORD_END
import com.folzy.sonar.core.text.WORD_START
import com.folzy.sonar.core.text.replaceAllLiteral
import com.folzy.sonar.core.text.splitWhitespace
import com.folzy.sonar.core.text.TrackText
import kotlinx.serialization.json.JsonElement
import okhttp3.Request

// Genius — обычный текст без таймкодов. Песня берётся, только если её исполнитель совпадает с нашим (или с фитом из
// названия), а название похоже (≥ 0.8). Порт `Genius` из `ios/Sonar/Core/Lyrics/LyricsSources.swift` (на ПК — `genius.rs`);
// те же правила — в `server/sonar/public_lyrics.py`. **Менять во всех местах: ПК, iOS, сервер, Android.** Не перенесено:
// аннотации (`referents`).
//
// Cloudflare на Genius может ответить «я не робот» — тогда понятная ошибка, а поиск откатывается на plain из lrclib.
// Запрос идёт через общий клиент приложения (`Http.client`) с мобильным браузерным агентом.

class Genius(private val transport: LyricsTransport, private val base: String = BASE) {
    /** Тело ответа или ошибка с понятной причиной. */
    private suspend fun get(url: String, query: List<Pair<String, String>> = emptyList()): String {
        val request = Request.Builder().url(Http.url(url, query)).header("User-Agent", Http.BROWSER_AGENT).build()
        return check(transport.send(request, TIMEOUT_MS))
    }

    /** Сырой текст песни (строки через `\n`) или `null`. */
    suspend fun text(artist: String, title: String): String? {
        val song = findSong(artist, title) ?: return null
        val text = lyricsFromHtml(get(song.url))
        return text.ifBlank { null }
    }

    /** Песня на Genius (адрес и id) по исполнителю и названию — строгий подбор ([pick]). */
    suspend fun findSong(artist: String, title: String): Song? {
        var clean = allBrackets.replaceAllLiteral(title, "").trim()
        if (clean.isEmpty()) clean = title
        val first = TrackText.firstArtist(artist)
        val keyword = TrackText.keywordTitle(title)
        val allowed = keyword.feats.map(TrackText::norm).toMutableSet()
        allowed += TrackText.norm(first)
        allowed.remove("")
        if (allowed.isEmpty()) return null
        val variants = listOf(clean, featTail.replaceAllLiteral(clean, ""), keyword.keywords, keyword.core)
            .filter { it.isNotEmpty() }.distinct()

        for ((i, q) in queries(first, clean, keyword.keywords, keyword.core).withIndex()) {
            val hits = mutableListOf<JsonElement>()
            for (page in 1..(if (i == 0) 1 else 2)) {
                val body = try {
                    get("$base/api/search/multi", listOf("q" to q, "per_page" to PER_PAGE.toString(), "page" to page.toString()))
                } catch (error: LyricsSourceError) {
                    if (error.status == HTTP_UNPROCESSABLE) break // запрос не понравился — следующий
                    throw error
                }
                val found = parseSourceJson(body, "Genius")["response"]["sections"].items.flatMap { it["hits"].items }
                hits += found
                if (found.size < PER_PAGE) break
            }
            pick(hits, variants, allowed)?.let { return it }
        }
        return null
    }

    data class Song(val url: String, val id: Int)

    companion object {
        const val BASE = "https://genius.com"
        const val MIN_TITLE = 0.8
        const val PER_PAGE = 5
        private const val TIMEOUT_MS = 12_000L
        private const val HTTP_UNPROCESSABLE = 422

        private val section = Regex("""^\[[^\]]*\]$""")
        private val allBrackets = Regex("""(?u)\s*[(\[][^)\]]*[)\]]|\s+(?iu:feat|ft)\.?\s.*$""")
        private val featTail = Regex("""(?iu)\s+(?:\+|&|x|w/|with)\s+.*$""")
        private val artistSplit =
            Regex("""(?iu)\s*(?:[,&+()]|$WORD_START(?:feat|ft)$WORD_END\.?|$WORD_START(?:x|and|with|и)$WORD_END)\s*""")

        fun artistNames(text: String): Set<String> =
            artistSplit.split(text).map(TrackText::norm).filter { it.isNotEmpty() }.toSet()

        /** Запросы по порядку: как есть, по ядру, по ключевым словам, только название, только исполнитель. */
        fun queries(first: String, clean: String, keywords: String, core: String): List<String> {
            val qs = mutableListOf("$first $clean", "$first $core", "$first $keywords")
            if (core.count { it.isLetter() } >= 3) qs += core
            qs += first
            val seen = mutableSetOf<String>()
            return qs.map { it.splitWhitespace().joinToString(" ") }.filter { it.isNotEmpty() && seen.add(it.lowercase()) }
        }

        /** Лучшая песня из выдачи: исполнитель из [allowed], название похоже на один из вариантов. */
        fun pick(hits: List<JsonElement>, variants: List<String>, allowed: Set<String>): Song? {
            var best: Song? = null
            var bestScore = -1.0
            for (hit in hits) {
                if (hit["type"].string != "song") continue
                val song = hit["result"]
                val url = song["url"].string ?: continue
                val names = artistNames(song["artist_names"].string.orEmpty()) + artistNames(song["primary_artist"]["name"].string.orEmpty())
                if (names.none { it in allowed }) continue // чужой исполнитель — не берём, даже если название то же
                val found = TrackText.norm(allBrackets.replaceAllLiteral(song["title"].string.orEmpty(), ""))
                val score = variants.maxOfOrNull { TrackText.similarity(TrackText.norm(it), found) } ?: 0.0
                if (best == null || score > bestScore) {
                    best = Song(url, song["id"].int ?: 0)
                    bestScore = score
                }
            }
            return if (best != null && bestScore >= MIN_TITLE) best else null
        }

        /** Ответ Genius: тело или ошибка с понятной причиной. */
        fun check(response: LyricsResponse): String {
            val body = response.text
            if (response.isSuccess) return body
            if (response.headers["cf-mitigated"] == "challenge" || body.contains("challenge-platform")) {
                throw LyricsSourceError(response.status, "Genius: Cloudflare требует проверку «я не робот»")
            }
            throw LyricsSourceError(response.status, "Genius: HTTP ${response.status}")
        }

        /** Заголовки частей («[Припев]», «[Куплет 1: …]») → пустая строка между куплетами. */
        fun stripSections(text: String): String =
            text.split('\n').joinToString("\n") { if (section.matches(it.trim())) "" else it }

        /** HTML-сущности: `&amp;`, `&#39;`, `&#x27;`… */
        fun unescape(s: String): String {
            if ('&' !in s) return s
            val out = StringBuilder()
            var pos = 0
            while (true) {
                val amp = s.indexOf('&', pos)
                if (amp < 0) break
                out.append(s, pos, amp)
                val semi = s.indexOf(';', amp)
                val char = if (semi in amp + 1 until amp + ENTITY_WINDOW) entity(s.substring(amp + 1, semi)) else null
                if (char == null) {
                    out.append('&')
                    pos = amp + 1
                } else {
                    out.appendCodePoint(char)
                    pos = semi + 1
                }
            }
            out.append(s, pos, s.length)
            return out.toString()
        }

        private const val ENTITY_WINDOW = 12
        private const val HEX = 16

        private fun entity(name: String): Int? = when {
            name == "amp" -> '&'.code
            name == "lt" -> '<'.code
            name == "gt" -> '>'.code
            name == "quot" -> '"'.code
            name == "apos" -> '\''.code
            name == "nbsp" -> ' '.code
            name.startsWith("#x") || name.startsWith("#X") -> name.drop(2).toIntOrNull(HEX)?.takeIf(::isScalar)
            name.startsWith("#") -> name.drop(1).toIntOrNull()?.takeIf(::isScalar)
            else -> null
        }

        private fun isScalar(code: Int): Boolean =
            code in 0..Character.MAX_CODE_POINT && code !in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code

        /** Текст из блоков `data-lyrics-container="true"`; вставки `data-exclude-from-selection` пропускаются. */
        fun lyricsFromHtml(html: String): String {
            val parts = StringBuilder()
            var depth = 0
            var skip = 0
            var pos = 0
            while (true) {
                val lt = html.indexOf('<', pos)
                if (lt < 0) break
                if (depth > 0 && skip == 0) parts.append(unescape(html.substring(pos, lt)))
                val gt = html.indexOf('>', lt)
                if (gt < 0) break
                val tag = html.substring(lt + 1, gt)
                pos = gt + 1
                val closing = tag.startsWith("/")
                val name = tag.dropWhile { it == '/' }.takeWhile { it.isAsciiAlphanumeric() }.lowercase()
                if (depth > 0) {
                    when {
                        name == "div" && !closing -> {
                            depth += 1
                            if (skip > 0 || tag.contains("""data-exclude-from-selection="true"""")) skip += 1
                        }
                        name == "div" -> {
                            skip = maxOf(0, skip - 1)
                            depth -= 1
                        }
                        name == "br" && skip == 0 -> parts.append('\n')
                    }
                } else if (name == "div" && !closing && tag.contains("""data-lyrics-container="true"""")) {
                    depth = 1
                    parts.append('\n')
                }
            }
            return parts.toString()
        }

        private fun Char.isAsciiAlphanumeric(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
    }
}
