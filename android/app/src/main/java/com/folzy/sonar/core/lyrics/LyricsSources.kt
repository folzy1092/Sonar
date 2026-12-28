package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.text.TrackText
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import okhttp3.Request

// lrclib.net — открытая база LRC без ключа. Порт `Lrclib` из `ios/Sonar/Core/Lyrics/LyricsSources.swift` (на ПК —
// `windows/src-tauri/src/lyrics/lrclib.rs`). **Менять во всех местах: ПК, iOS, Android.** Genius — `LyricsGenius.kt`.

/** Разбор тела JSON; битый — понятная ошибка источника. */
internal fun parseSourceJson(body: String, source: String): JsonElement =
    try {
        SonarJson.parseToJsonElement(body)
    } catch (_: SerializationException) {
        throw LyricsSourceError(0, "$source: ответ не разобрать")
    }

/** Запрос, который можно повторить другим путём: любая ошибка, кроме отмены корутины. */
internal inline fun <T> attempt(block: () -> T): T? =
    try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

class Lrclib(private val transport: LyricsTransport, private val api: String = API) {
    /** Запись lrclib. */
    data class Record(
        val trackName: String?,
        val duration: Double?,
        val instrumental: Boolean = false,
        val synced: String?,
        val plain: String?,
        /** Синхронный текст пословный (из `lyricsfile`, `Lyricsfile.kt`). */
        val wordSynced: Boolean = false,
    ) {
        companion object {
            /** `hasWordSync` + `lyricsfile` — пословный текст вместо `syncedLyrics`; кривой `lyricsfile` — обычный. */
            fun from(json: JsonElement): Record {
                val words = if (json["hasWordSync"].bool == true) json["lyricsfile"].string?.let(Lyricsfile::toLRC) else null
                return Record(
                    trackName = json["trackName"].string,
                    duration = json["duration"].number,
                    instrumental = json["instrumental"].bool ?: false,
                    synced = words ?: json["syncedLyrics"].string,
                    plain = json["plainLyrics"].string,
                    wordSynced = words != null,
                )
            }
        }
    }

    data class Found(val synced: String? = null, val plain: String? = null)

    /** 404 — `null`; другой не-2xx — ошибка. */
    private suspend fun json(path: String, query: List<Pair<String, String>>): JsonElement? {
        val request = Request.Builder().url(Http.url("$api/$path", query)).header("User-Agent", USER_AGENT).build()
        val response = transport.send(request, TIMEOUT_MS)
        if (response.status == 404) return null
        if (!response.isSuccess) throw LyricsSourceError(response.status, "lrclib $path: HTTP ${response.status}")
        return parseSourceJson(response.text, "lrclib")
    }

    /**
     * Поиск по исполнителю и названию: `/get` (точно, с длительностью), потом `/search`. Синхронный текст важнее: plain
     * запоминается, но поиск synced идёт дальше.
     */
    suspend fun fetch(artist: String, title: String, duration: Double): Found {
        var bestPlain: String? = null
        for (name in TrackText.artistVariants(artist)) {
            val query = buildList {
                add("artist_name" to name)
                add("track_name" to title)
                if (duration > 0) add("duration" to duration.roundToInt().toString())
            }
            // 5xx на /get — не сбой: lrclib не дождался внешних источников. Дальше спрашиваем /search.
            val record = attempt { json("get", query) }
            if (record != null && record.isObject) {
                val found = pick(listOf(Record.from(record)), duration, title)
                if (found.synced != null) return found
                bestPlain = bestPlain ?: found.plain
            }
            val titles = mutableListOf(title)
            val clean = TrackText.cleanTitle(title)
            if (clean.isNotEmpty() && clean != title) titles += clean
            for (t in titles) {
                val records = json("search", listOf("artist_name" to name, "track_name" to t))?.items?.map(Record::from).orEmpty()
                val found = pick(records, duration, title)
                if (found.synced != null) return found
                bestPlain = bestPlain ?: found.plain
            }
        }
        return Found(plain = bestPlain)
    }

    /** Явный выбор версии. В отличие от автопоиска оставляем другие издания с объяснением. */
    internal suspend fun alternatives(query: LyricsQuery): List<LyricEdition> {
        if (query.artist.isBlank() || query.title.isBlank() || query.key.startsWith("local:")) return emptyList()
        val title = TrackText.cleanTitle(query.title).ifBlank { query.title }
        val results = json("search", listOf("artist_name" to query.artist, "track_name" to title)) ?: return emptyList()
        return results.items.asSequence().take(50).mapNotNull { row ->
            LyricEdition.from(Record.from(row), query, row["artistName"].string.orEmpty())
        }.distinctBy { it.lyrics.lines }.take(12).toList()
    }

    companion object {
        const val API = "https://lrclib.net/api"
        const val USER_AGENT = "Sonar (https://github.com/folzy1092/Sonar)"

        /** Насколько длительность в lrclib может отличаться от трека, секунд. */
        const val DURATION_SLACK = 4.0
        private const val TIMEOUT_MS = 10_000L

        fun fits(record: Record, duration: Double): Boolean {
            val d = record.duration
            if (duration <= 0 || d == null) return true
            return abs(d - duration) <= DURATION_SLACK
        }

        private fun has(text: String?): Boolean = !text.isNullOrBlank()

        // Менять вместе с lrclib.rs и LyricsSources.swift. Первое слово — часть названия.
        private val separators = Regex("""[^\p{L}\p{N}]+""")
        internal fun version(title: String): Int {
            val words = title.lowercase().split(separators).filter { it.isNotEmpty() }.drop(1)
            var bits = 0
            if ("live" in words || "концертная" in words) bits += 1
            if ("remix" in words || "ремикс" in words) bits += 2
            if ("spedup" in words || words.zipWithNext().any { (a,b) -> a == "sped" && b == "up" }) bits += 4
            return bits
        }

        fun pick(results: List<Record>, duration: Double, title: String): Found {
            val wanted = TrackText.cleanTitle(title).lowercase()
            val edition = version(title)
            val fitting = results.filter { !it.instrumental && fits(it, duration) && version(it.trackName.orEmpty()) == edition }
            fun other(r: Record) = wanted.isEmpty() || TrackText.cleanTitle(r.trackName.orEmpty()).lowercase() != wanted
            fun delta(r: Record) = if (duration <= 0) 0 else r.duration?.let { (abs(it - duration) * 1000 + 0.5).toInt() } ?: Int.MAX_VALUE
            val synced = fitting.filter { r ->
                val text = r.synced ?: return@filter false
                text.isNotBlank() && (duration <= 0 || LyricsParser.parseLRC(text, duration).none { line ->
                    line.text.isNotEmpty() && (line.start > duration + 0.5 || line.words.any { it.start > duration + 0.5 })
                })
            }.minWithOrNull(compareBy(::other, { delta(it) > 1000 }, { !it.wordSynced }, ::delta))
            val plain = fitting.filter { has(it.plain) }.minWithOrNull(compareBy(::other, ::delta))
            return Found(synced?.synced, plain?.plain)
        }
    }
}
