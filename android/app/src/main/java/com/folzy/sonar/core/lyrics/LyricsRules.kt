package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.text.DashArtists
import com.folzy.sonar.core.text.TrackText
import com.folzy.sonar.core.text.trimmedText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Request

// Правила поиска текста — порт `ios/Sonar/Core/Lyrics/LyricsRules.swift` (на ПК — `windows/src-tauri/src/lyrics/rules.rs`;
// docs/POLISH_PROMPT.md п. 7, docs/TITLE_SPLIT.md): словарь «артист-трек», перезаливщики, настоящие авторы, ручные пары
// на трек и игнор. Запасной источник — файл `updates/lyrics-rules.json` из репо: вшитые значения по умолчанию, файл
// перечитывается раз в сутки (не вышло — через час). Здесь же — память промахов по вариантам перезалива.
// **Менять во всех местах: ПК, iOS, Android.**

/** Ручная пара на трек: искать текст по ней вместо всех шагов. */
data class ManualPair(val artist: String, val title: String, val display: Boolean = false)

/** Готовые к поиску правила. */
class LyricsRuleSet private constructor(
    val dash: DashArtists,
    private val reuploaders: Set<String>,
    /** Ники загрузивших, чьи заливы — оригиналы: показ как есть, текст сначала по «ник — название как есть». */
    private val authors: Set<String>,
    private val pairs: Map<String, ManualPair>,
    private val ignore: Set<String>,
) {
    constructor() : this(DashArtists.standard, emptySet(), emptySet(), emptyMap(), emptySet())

    /** Залившего этого трека нет смысла считать артистом — разбор «артист - трек» идёт первым. */
    fun isReuploader(artist: String): Boolean = TrackText.norm(artist).let { it.isNotEmpty() && it in reuploaders }

    /** Загрузивший — настоящий автор: его трек не перезалив. Сравнение как у перезаливщиков (регистр, знаки, ё/е). */
    fun isAuthor(uploader: String): Boolean = TrackText.norm(uploader).let { it.isNotEmpty() && it in authors }

    fun pair(key: String): ManualPair? = pairs[key]

    /** Текста у трека точно нет — не искать. */
    fun isIgnored(key: String): Boolean = key in ignore

    companion object {
        /** Больше записей в файле не берём — защита от битого файла. */
        const val MAX_ENTRIES = 5000

        private class Broken : Exception()

        /** Разобрать файл правил; битый или слишком большой — `null`. Незнакомые поля (`about`) — мимо. */
        fun parse(json: String): LyricsRuleSet? {
            val root = try {
                SonarJson.parseToJsonElement(json) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null
            return try {
                build(root)
            } catch (_: Broken) {
                null
            }
        }

        private fun build(root: JsonObject): LyricsRuleSet {
            val dash = strings(root["dash_artists"])
            val reuploaders = strings(root["reuploaders"]).orEmpty()
            val authors = strings(root["authors"]).orEmpty()
            val ignore = strings(root["ignore"]).orEmpty()
            val pairsJson = root["pairs"].takeUnless { it == null || it is JsonNull }
            val pairsObject = pairsJson?.let { it as? JsonObject ?: throw Broken() } ?: JsonObject(emptyMap())
            val sizes = listOf(dash.orEmpty().size, reuploaders.size, authors.size, ignore.size, pairsObject.size)
            if (sizes.any { it > MAX_ENTRIES }) throw Broken()
            val pairs = mutableMapOf<String, ManualPair>()
            for ((key, value) in pairsObject) {
                val entry = value as? JsonObject ?: throw Broken()
                val artist = entry["artist"]?.string ?: throw Broken()
                val title = entry["title"]?.string ?: throw Broken()
                if (key.isBlank() || artist.isBlank() || title.isBlank()) continue
                pairs[key.trimmedText()] = ManualPair(artist, title, entry["display"]?.bool ?: false)
            }
            return LyricsRuleSet(
                dash = DashArtists.fromLoaded(dash),
                reuploaders = reuploaders.map(TrackText::norm).filter { it.isNotEmpty() }.toSet(),
                authors = authors.map(TrackText::norm).filter { it.isNotEmpty() }.toSet(),
                pairs = pairs,
                ignore = ignore.map { it.trimmedText() }.filter { it.isNotEmpty() }.toSet(),
            )
        }

        /** Нет поля — `null`; не массив строк — файл битый. */
        private fun strings(element: JsonElement?): List<String>? {
            if (element == null || element is JsonNull) return null
            val array = element as? JsonArray ?: throw Broken()
            return array.map { it.string ?: throw Broken() }
        }
    }
}

/** Откуда берутся правила кроме файла в репо: сервер Sonar (`GET /lyrics/rules`). */
interface LyricsRuleSource {
    /** Тело ответа или `null` — сервер недоступен (не вошли, офлайн, пауза, сбой, не 2xx). */
    suspend fun rules(): String?
}

/** Правила сейчас, их обновление из репо и промахи по вариантам перезалива этого запуска. */
class LyricsRules(
    private val remote: String? = REMOTE,
    rules: LyricsRuleSet = LyricsRuleSet(),
    private val journal: Journal = Journal.None,
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    @Volatile
    var current: LyricsRuleSet = rules
        private set

    /** Сервер Sonar, когда вошли (`ServerFirstLyrics`): правила спрашиваем у него раньше файла на GitHub. */
    @Volatile
    private var server: LyricsRuleSource? = null
    private val lock = Any()
    private var nextCheck: Long? = null
    private val misses = mutableMapOf<String, Long>()

    /** Текущий момент (мс, монотонные часы). */
    fun now(): Long = clock()

    fun useServer(source: LyricsRuleSource?) {
        server = source
    }

    /**
     * Перечитать правила, если пора: сначала с сервера Sonar, не ответил — файл с GitHub. Сбой — в журнал, правила остаются
     * прежними. `remote == null` — без сети (тесты).
     */
    suspend fun refreshIfDue(transport: LyricsTransport) {
        val url = remote ?: return
        synchronized(lock) {
            val now = clock()
            val next = nextCheck
            if (next != null && now - next < 0) return
            nextCheck = now + RETRY_AFTER_MS // пока идёт запрос, второй не начинаем
        }
        var failure = ""
        val own = server?.let { attempt { it.rules() } }?.let(LyricsRuleSet::parse)
        if (own != null) return accept(own)
        try {
            val response = transport.send(Request.Builder().url(url).header("Cache-Control", "no-cache").build(), FETCH_TIMEOUT_MS)
            if (!response.isSuccess) throw LyricsSourceError(response.status, "HTTP ${response.status}")
            accept(LyricsRuleSet.parse(response.text) ?: throw LyricsSourceError(response.status, "файл не разобрать"))
            return
        } catch (error: LyricsSourceError) {
            failure = error.message
        } catch (error: java.io.IOException) {
            failure = error.javaClass.simpleName
        }
        journal.warn("тексты: правила недоступны — $failure")
        synchronized(lock) { nextCheck = clock() + RETRY_AFTER_MS }
    }

    private fun accept(rules: LyricsRuleSet) {
        current = rules
        synchronized(lock) { nextCheck = clock() + REFRESH_EVERY_MS }
    }

    /** Промах ещё помнится. */
    fun missIsFresh(key: String, now: Long): Boolean = synchronized(lock) { misses[key]?.let { now - it < 0 } ?: false }

    fun rememberMiss(key: String, now: Long) = synchronized(lock) {
        misses.entries.removeAll { now - it.value >= 0 }
        misses[key] = now + VARIANT_RECHECK_MS
        Unit
    }

    /** Ручная перепроверка трека — пробовать варианты снова. */
    fun forgetMiss(key: String) = synchronized(lock) {
        misses.remove(key)
        Unit
    }

    companion object {
        const val REMOTE = "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/lyrics-rules.json"

        /** Перечитывать файл правил раз в сутки… */
        const val REFRESH_EVERY_MS = 24 * 3600 * 1000L

        /** …а не вышло — через час. */
        const val RETRY_AFTER_MS = 3600 * 1000L
        const val FETCH_TIMEOUT_MS = 10_000L

        /** Промах по вариантам перезалива помнится столько. */
        const val VARIANT_RECHECK_MS = 6 * 3600 * 1000L
        private const val NANOS_PER_MS = 1_000_000L
    }
}
