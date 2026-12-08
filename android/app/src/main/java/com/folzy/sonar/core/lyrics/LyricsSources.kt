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

        /** Лучший результат: сначала с тем же названием (без «(prod. …)»), потом любой подходящий. */
        fun pick(results: List<Record>, duration: Double, title: String): Found {
            val wanted = TrackText.cleanTitle(title).lowercase()
            val fitting = results.filter { !it.instrumental && fits(it, duration) }
            fun same(r: Record) = wanted.isNotEmpty() && TrackText.cleanTitle(r.trackName.orEmpty()).lowercase() == wanted
            // то же название важнее, пословный — важнее построчного (как ПК `lrclib.rs` `pick`)
            val withSynced = fitting.filter { has(it.synced) }
            val bestSynced = withSynced.firstOrNull { same(it) && it.wordSynced } ?: withSynced.firstOrNull(::same)
                ?: withSynced.firstOrNull { it.wordSynced } ?: withSynced.firstOrNull()
            val withPlain = fitting.filter { has(it.plain) }
            val bestPlain = withPlain.firstOrNull(::same) ?: withPlain.firstOrNull()
            return Found(bestSynced?.synced, bestPlain?.plain)
        }
    }
}
