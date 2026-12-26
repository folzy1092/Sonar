package com.folzy.sonar.features.settings

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.features.account.Translate
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// «Отправить журнал» — порт части `ios/Sonar/Features/Settings/System/AboutSection.swift` и `Core/Diagnostics/ReportServer.swift`
// (ПК — `windows/src-tauri/src/crashlog.rs` `server_body`, `send_now`): конец журнала приложения уходит на сервер
// (`POST /reports`, docs/API.md §5г), в ответ код `SN-XXXXX` — его показываем крупно и кладём в буфер. Вход не нужен: сессия,
// если есть, лишь даёт серверу логин для подписи. **Тело запроса, размер журнала и тексты — как на iPhone и ПК: менять во всех местах.**
//
// Журнала в файле на Android нет: приложение пишет в `Log` (logcat), а свой процесс `logcat -d` читает без особых прав.
// Всё, что уходит на сервер, сначала проходит `ReportLog.redact`: токены и пароли в журнал попасть не должны, но если
// попали (текст ошибки, адрес с ключом в запросе) — они закрываются «***».

object ReportLog {
    /** Сервер принимает 512 КБ журнала; шлём конец — он ближе к сбою (`ReportServer.logMax` на iPhone). */
    const val LOG_MAX = 480 * 1024
    const val PLATFORM = "android"
    const val PATH = "reports"
    const val MASK = "***"

    const val FAILED = "Не удалось отправить журнал. Попробуй еще раз."
    const val SESSION_ENDED = "Сессия закончилась — войди заново"
    const val TOO_MANY = "Слишком много отчётов, попробуй через час"
    const val COPIED = "Код {code} скопирован — вставь его в обращение"
    const val NO_CODE_MESSAGE = "Сервер не прислал код"

    private const val NEWLINE: Byte = 0x0A
    private const val CONTINUATION_MASK = 0xC0
    private const val CONTINUATION_BITS = 0x80
    private const val STATUS_TOO_MANY = 429
    private const val MIN_SECRET_LENGTH = 6

    /** Конец текста не длиннее [maxBytes] байт UTF-8: с начала строки, букву посреди байтов не рвём (`ReportServer.tail`). */
    fun tail(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var start = bytes.size - maxBytes
        val newline = (start until bytes.size).firstOrNull { bytes[it] == NEWLINE }
        if (newline != null && newline + 1 < bytes.size) {
            start = newline + 1
        } else {
            while (start < bytes.size && (bytes[start].toInt() and CONTINUATION_MASK) == CONTINUATION_BITS) start++
        }
        return String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }

    private val secretPatterns: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""") to "Bearer $MASK",
        Regex("""(?i)\bOAuth\s+[A-Za-z0-9._~+/=-]+""") to "OAuth $MASK",
        // заголовки `Cookie:` / `Set-Cookie:` — вся строка: в ней несколько пар через `;`, любая может быть сессией
        Regex("""(?i)\b(set-cookie|cookie)(\s*:\s*)[^\r\n]+""") to "$1$2$MASK",
        // `token=…`, `password: …`, `"api_key":"…"`: значение до пробела, запятой, `&` или кавычки
        Regex(
            """(?i)(authorization|access_token|oauth_token|session_token|refresh_token|token|password|passwd|secret|api[_-]?key|""" +
                """client[_-]?id|sp_dc|cookie)""" +
                """("?\s*[=:]\s*)("[^"]*"|'[^']*'|[^\s,;&"'}\]]+)""",
        ) to "$1$2$MASK",
        // JWT: три части через точку
        Regex("""\b[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b""") to MASK,
    )

    /** Значения входов в сервисы (client_id, токены SoundCloud и Яндекса) — закрыть по точному значению. Пустые отбрасываются. */
    fun serviceSecrets(snapshot: Collection<MusicCore.ServiceKeys>): List<String> =
        snapshot.flatMap { it.fields.values }.filterNotNull().filter { it.isNotBlank() }.distinct()

    /** Закрыть токены и пароли: по виду (`Bearer …`, `token=…`) и по точному значению ([secrets] — токен текущей сессии). */
    fun redact(text: String, secrets: List<String> = emptyList()): String {
        var out = secrets.filter { it.length >= MIN_SECRET_LENGTH }.fold(text) { acc, secret -> acc.replace(secret, MASK) }
        for ((pattern, replacement) in secretPatterns) out = pattern.replace(out, replacement)
        return out
    }

    /**
     * Текст отчёта: [header] (версия, телефон, время) и конец журнала [log] — всё закрыто [redact] и не длиннее [maxBytes].
     * Шапка идёт всегда: сервер отвергает пустой `log`.
     */
    fun journalText(header: String, log: String, secrets: List<String> = emptyList(), maxBytes: Int = LOG_MAX): String {
        val head = redact(header, secrets).trimEnd() + "\n"
        val room = maxBytes - head.toByteArray(Charsets.UTF_8).size
        if (room <= 0) return tail(head, maxBytes)
        // сначала хвост, потом редакция: закрывать весь logcat ради последних строк незачем; редакция может удлинить строку
        // (`token=a` → `token=***`), поэтому режем ещё раз
        return head + tail(redact(tail(log, room), secrets), room)
    }

    /** «Sonar 1.0 (12) · Android 15 · Google Pixel 9» и время отчёта — шапка журнала. */
    fun header(version: String, build: Int?, os: String, deviceName: String, stampMs: Long): String {
        val numbered = if (build != null) "$version ($build)" else version
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(stampMs))
        return "Sonar $numbered · $os · $deviceName\n$time UTC\n"
    }

    /** Подпись отчёта (как на iPhone, платформа — Android): сервер добавит к ней код, аккаунт и платформу. */
    fun caption(version: String, build: Int?, deviceId: String?): String {
        val numbered = if (build != null) "$version ($build)" else version
        return "📤 Журнал из «О приложении» · Android · Sonar $numbered" + (deviceId?.let { "\nустройство $it" } ?: "")
    }

    fun fileName(build: Int?, stampSeconds: Long): String = "sonar-${build ?: "?"}-$stampSeconds.log"

    /** Тело `POST /reports`: `{caption, name, log, platform, version, device_id}`. */
    fun body(caption: String, name: String, log: String, version: String, deviceId: String?): JsonObject {
        val fields = linkedMapOf(
            "caption" to JsonPrimitive(caption),
            "name" to JsonPrimitive(name),
            "log" to JsonPrimitive(log),
            "platform" to JsonPrimitive(PLATFORM),
            "version" to JsonPrimitive(version),
        )
        if (deviceId != null) fields["device_id"] = JsonPrimitive(deviceId)
        return JsonObject(fields)
    }

    /** Код из ответа сервера; нет, пустой или не JSON — `null` (отчёт при этом принят, но без кода кнопка бесполезна). */
    fun code(response: ByteArray): String? {
        val json = runCatching { SonarJson.parseToJsonElement(response.decodeToString()) }.getOrNull() ?: return null
        return json["code"].string?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Подсказка под кодом: «Код SN-ABCDE скопирован — вставь его в обращение». */
    fun copiedHint(code: String, translate: Translate = { key, params -> t(key, params) }): String =
        translate(COPIED, mapOf("code" to code))

    /**
     * Текст ошибки под кнопкой. Как на iPhone — одна фраза про интернет; но лимит отчётов и конец сессии честно называем:
     * «проверь интернет» им не поможет. Отмену не глотаем.
     */
    fun failureText(error: Throwable, translate: Translate = { key, params -> t(key, params) }): String {
        if (error is CancellationException) throw error
        if (error is ApiError) {
            if (error.kind == ApiError.Kind.UNAUTHORIZED) return translate(SESSION_ENDED, emptyMap())
            if (error.status == STATUS_TOO_MANY) return translate(TOO_MANY, emptyMap())
            return when (error.kind) {
                ApiError.Kind.NETWORK, ApiError.Kind.SERVER_OFF -> translate(error.message, emptyMap())
                ApiError.Kind.SERVER -> translate(ApiError.SERVER_RESPONSE_HINT, emptyMap())
                else -> translate(FAILED, emptyMap())
            }
        }
        return translate(FAILED, emptyMap())
    }
}

/** Что отправили: код журнала и подсказка. Нужен для экрана и тестов. */
sealed interface LogSend {
    data object Idle : LogSend

    data object Sending : LogSend

    data class Sent(val code: String) : LogSend

    /** [text] — готовый текст ошибки. */
    data class Failed(val text: String) : LogSend
}

/** Отправка журнала на сервер: тело — [ReportLog.body], ответ — код. Сеть — через общий [ApiClient] (сторож офлайна, лимит 15 с). */
class ReportSender(private val api: ApiClient) {
    /** Код журнала. Сервер принял, но кода не прислал — ошибка: без кода кнопка бесполезна. */
    suspend fun send(caption: String, name: String, log: String, version: String, deviceId: String?): String {
        val response = api.data("POST", ReportLog.PATH, body = ReportLog.body(caption, name, log, version, deviceId))
        return ReportLog.code(response) ?: throw ApiError(200, "no_code", ReportLog.NO_CODE_MESSAGE)
    }
}

/**
 * Кнопка «Отправить журнал»: Idle → Sending → Sent(код) | Failed. Повторное нажатие во время отправки игнорируется;
 * успех зовёт [onSent] (экран кладёт код в буфер).
 */
class ReportLogController(
    private val scope: CoroutineScope,
    private val job: suspend () -> String,
    private val onSent: (String) -> Unit = {},
    private val translate: Translate = { key, params -> t(key, params) },
) {
    private val _state = MutableStateFlow<LogSend>(LogSend.Idle)
    val state: StateFlow<LogSend> = _state.asStateFlow()

    fun send() {
        if (_state.value == LogSend.Sending) return
        _state.value = LogSend.Sending
        scope.launch {
            try {
                val code = job()
                onSent(code)
                _state.value = LogSend.Sent(code)
            } catch (cancel: CancellationException) {
                _state.value = LogSend.Idle
                throw cancel
            } catch (error: Exception) {
                _state.value = LogSend.Failed(ReportLog.failureText(error, translate))
            }
        }
    }
}

/** Журнал этого приложения из logcat: свой процесс читает свои строки без разрешений. Не вышло — пустая строка (шапка всё равно уйдёт). */
object LogcatJournal {
    private const val LINES = 4_000
    private const val WATCHDOG_MS = 10_000L

    suspend fun read(): String = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", LINES.toString()).redirectErrorStream(true).start()
            coroutineScope {
                // `logcat -d` сам завершается; сторож — на случай, если система его подвесила
                val watchdog = launch {
                    delay(WATCHDOG_MS)
                    process.destroy()
                }
                try {
                    process.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    watchdog.cancel()
                    process.destroy()
                }
            }
        } catch (_: IOException) {
            ""
        } catch (_: SecurityException) {
            ""
        }
    }
}
