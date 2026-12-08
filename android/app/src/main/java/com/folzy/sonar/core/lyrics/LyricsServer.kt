package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.text.trimmedText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Тексты с сервера Sonar (docs/PACK_1.md §5, API.md «Тексты») — порт `ios/Sonar/Core/Lyrics/LyricsServer.swift` (на ПК —
// `lyrics/server.rs`), правила менять во всех местах: до lrclib → Genius спросить свой текст (`GET /lyrics/<ref>` — для
// этого пользователя или общий), не нашлось нигде — сказать серверу (`POST /lyrics/misses`, только ссылка, исполнитель и
// название), правила разбора перезаливов — `GET /lyrics/rules` (файл из репо — запасной, `LyricsRules`). Без входа и в
// офлайне — ничего не спрашиваем. Запросы идут через общий клиент `ApiClient` (сессия и 401 — его забота).

object LyricsServer {
    /** Подпись источника: меню текста пишет «Текст добавлен в Sonar». */
    const val SOURCE = "Sonar"

    /** Сервер молчит дольше — ищем как обычно: lrclib не должен ждать зависшее соединение. */
    const val TIMEOUT_MS = 2_000L

    /** Правила — файл побольше: ждём дольше. */
    const val RULES_TIMEOUT_MS = 10_000L

    /** После сетевого сбоя столько сервер про тексты не спрашиваем (404 — не сбой). */
    const val PAUSE_MS = 5 * 60 * 1000L

    /** Текст из кэша сверяем с сервером не чаще (свой текст могли добавить, поменять или снять). */
    const val RECHECK_MS = 6 * 3600 * 1000L

    /** Локальные файлы на сервер не отправляем: текст никто не увидит, а имя файла может быть личным. `/` — не часть пути. */
    fun asksServer(ref: String): Boolean = ref.isNotEmpty() && !ref.startsWith("local:") && '/' !in ref && '\\' !in ref

    /** Пора ли сверить кэш с сервером (раз в [RECHECK_MS]; часы назад — сверяем). */
    fun recheckDue(last: Long?, now: Long): Boolean = last == null || now - last >= RECHECK_MS || last > now

    /** Что ответил сервер. */
    sealed interface Own {
        data class Found(val lyrics: Lyrics) : Own

        /** Своего текста нет (404). */
        data object Missing : Own

        /** Сбой, пауза после сбоя — не знаем. */
        data object Unknown : Own
    }

    /** Ответ `GET /lyrics/<ref>` → текст. Пустой или битый — `null`. */
    fun lyrics(body: String, duration: Double): Lyrics? {
        val json = try {
            SonarJson.parseToJsonElement(body)
        } catch (_: SerializationException) {
            return null
        }
        val text = json["text"].string?.trimmedText()?.takeIf { it.isNotEmpty() } ?: return null
        val synced = json["synced"].bool ?: false
        val lines = if (synced) LyricsParser.parseLRC(text, duration) else LyricsParser.plainLines(text)
        if (lines.isEmpty()) return null
        return Lyrics.build(lines, synced = synced && lines.any { it.start > 0 }, source = SOURCE)
    }

    /** Тело `POST /lyrics/misses`: `{misses: [{ref, artist, title}]}`. */
    fun missBody(query: LyricsQuery): JsonObject = buildJsonObject {
        put(
            "misses",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("ref", query.key)
                        put("artist", query.artist)
                        put("title", query.title)
                    },
                )
            },
        )
    }
}

/** Ответ сервера Sonar: HTTP-код (0 — не дошли: сеть, таймаут, офлайн) и тело. */
class ServerReply(val status: Int, val body: ByteArray = ByteArray(0)) {
    val text: String get() = body.decodeToString()

    val isSuccess: Boolean get() = status in 200..299
}

/** Как тексты ходят к серверу Sonar (в тестах — заглушка). */
interface LyricsServerLink {
    /** Вошли, сервер включён, не офлайн — тогда спрашиваем. */
    fun isAvailable(): Boolean

    suspend fun get(path: String, timeoutMs: Long): ServerReply

    suspend fun post(path: String, body: JsonElement, timeoutMs: Long): ServerReply
}

/** Общий клиент `ApiClient`: сессия и адрес — его, `401` стирает сессию сам. */
class ApiLyricsServerLink(
    private val api: ApiClient,
    private val signedIn: () -> Boolean,
    private val offline: () -> Boolean = { OfflineFlag.isOn },
) : LyricsServerLink {
    override fun isAvailable(): Boolean = signedIn() && !offline()

    override suspend fun get(path: String, timeoutMs: Long): ServerReply = reply(timeoutMs) { api.data("GET", path) }

    override suspend fun post(path: String, body: JsonElement, timeoutMs: Long): ServerReply =
        reply(timeoutMs) { api.data("POST", path, body = body) }

    private suspend fun reply(timeoutMs: Long, request: suspend () -> ByteArray): ServerReply {
        val bytes = try {
            withTimeoutOrNull(timeoutMs) { request() } ?: return ServerReply(0)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: ApiError) {
            val reached = error.kind != ApiError.Kind.NETWORK && error.kind != ApiError.Kind.SERVER_OFF
            return ServerReply(if (reached) error.status else 0)
        }
        return ServerReply(HTTP_OK, bytes)
    }

    private companion object {
        const val HTTP_OK = 200
    }
}

/** Пауза после сетевого сбоя: общая на все запросы текстов. */
class LyricsServerHealth(private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile
    private var downUntil = 0L

    val isDown: Boolean get() = clock() < downUntil

    fun failed() {
        downUntil = clock() + LyricsServer.PAUSE_MS
    }
}

/** Поиск с сервером впереди: свой текст Sonar → обычный поиск (`LyricsFinder`) → промах серверу. */
class ServerFirstLyrics(
    private val inner: LyricsProviding,
    private val link: LyricsServerLink,
    private val rules: LyricsRules,
    private val scope: CoroutineScope,
    private val health: LyricsServerHealth = LyricsServerHealth(),
) : LyricsProviding {
    private val ruleSource = object : LyricsRuleSource {
        override suspend fun rules(): String? =
            link.get("lyrics/rules", LyricsServer.RULES_TIMEOUT_MS).takeIf { it.isSuccess }?.text
    }

    /** Вошли, не офлайн, сервер не в паузе после сбоя и трек не локальный — тогда спрашиваем. */
    private fun reachable(query: LyricsQuery): Boolean =
        LyricsServer.asksServer(query.key) && !health.isDown && link.isAvailable()

    override suspend fun find(query: LyricsQuery): Lyrics? {
        val reachable = reachable(query)
        rules.useServer(if (reachable) ruleSource else null)
        if (reachable) {
            val own = ask(query)
            if (own is LyricsServer.Own.Found) return own.lyrics
        }
        val found = inner.find(query)
        // инструментал из правил — не промах; «не найдено» показываем сразу, промах уходит фоном
        if (found == null && reachable && !rules.current.isIgnored(query.key)) scope.launch { reportMiss(query) }
        return found
    }

    /**
     * Сверка текста из кэша со своим на сервере: новый или поменялся — он; свой сняли — обычный поиск (ничего — пустой
     * текст); сервер не ответил или всё как было — `null`.
     */
    override suspend fun recheckOwn(query: LyricsQuery, cached: Lyrics): Lyrics? {
        if (!reachable(query)) return null
        return when (val own = ask(query)) {
            is LyricsServer.Own.Found -> own.lyrics.takeIf { it != cached }
            LyricsServer.Own.Missing ->
                if (cached.source != LyricsServer.SOURCE) {
                    null
                } else {
                    try {
                        inner.find(query) ?: Lyrics(emptyList(), synced = false, source = "")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null // сеть не ответила — пусть остаётся прежний
                    }
                }
            LyricsServer.Own.Unknown -> null
        }
    }

    override suspend fun recheck(key: String) = inner.recheck(key)

    suspend fun ask(query: LyricsQuery): LyricsServer.Own {
        val reply = link.get("lyrics/${query.key}", LyricsServer.TIMEOUT_MS)
        if (reply.status == 0) {
            health.failed()
            return LyricsServer.Own.Unknown
        }
        return when (reply.status) {
            HTTP_OK -> LyricsServer.lyrics(reply.text, query.duration)?.let { LyricsServer.Own.Found(it) } ?: LyricsServer.Own.Missing
            HTTP_NOT_FOUND -> LyricsServer.Own.Missing
            else -> LyricsServer.Own.Unknown
        }
    }

    suspend fun reportMiss(query: LyricsQuery) {
        try {
            link.post("lyrics/misses", LyricsServer.missBody(query), LyricsServer.TIMEOUT_MS)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // промах — необязательная весть: не дошла, ну и ладно
        }
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_NOT_FOUND = 404
    }
}
