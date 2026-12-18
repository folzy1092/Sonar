package com.folzy.sonar.core.share

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Ссылка «Поделиться» треком — порт ПК (`windows/src/lib/share-link.ts` + `share.ts`) и iPhone
// (`ios/Sonar/Core/Share/ShareLinkCodec.swift`). Длинная ссылка: `https://try-sonar.ru/t/#<данные>`, данные — компактный
// JSON → UTF-8 → base64url; **строка должна выйти байт в байт той же**, что на ПК и iPhone (общий пример —
// `site/src/lib/share-link.fixture.json`). Короткая — `try-sonar.ru/t/<код>`, код выдаёт сервер (`POST /api/share`).
// Формат менять сразу во всех трёх местах и на сайте. Двойников (треки того же трека в других сервисах) Android пока не
// ищет — ссылка собирается по одному треку, как `quickShareLink` на ПК.

/** Данные ссылки; поля названы как в хэше (`t`, `a`, `d`, `c`, `src`, `ids`, `sl`, `play`, `by`). */
data class ShareData(
    /** Название. */
    val t: String,
    /** Артист. */
    val a: String,
    /** Откуда делились: `ym` / `sc` / `yt` / `sp`. */
    val src: String,
    /** Id трека в сервисах, где он есть (без префикса ref). */
    val ids: Map<String, String>,
    /** Длительность, с. */
    val d: Int? = null,
    /** Обложка: https и только с хостов сервисов. */
    val c: String? = null,
    /** Путь SoundCloud «user/slug» — для кнопки на сайте. */
    val sl: String? = null,
    /** Что сайт играет по умолчанию: `yt` или `sc`. */
    val play: String? = null,
    /** Кто поделился — `@username` без «@»; в тело запроса не идёт (его ставит сервер). */
    val by: String? = null,
)

object ShareLinkCodec {
    const val VERSION = 1

    /** Длиннее — выкидываем обложку. */
    const val MAX_LENGTH = 600
    const val SITE = "https://try-sonar.ru"

    val SERVICES: List<String> = listOf("ym", "sc", "yt", "sp")

    private const val TEXT_MAX = 160
    private const val COVER_MAX = 400
    private const val DURATION_LIMIT_S = 6 * 3600
    private const val MS_PER_SECOND = 1000
    private const val HEX_RADIX = 16
    private const val HEX_WIDTH = 4
    private const val HTTPS_PORT = 443

    // ASCII-классы явно: `\d` и `\w` у разных движков понимают разное (в JS — только ASCII, в других — ещё и Unicode)
    private val ID_RE = mapOf(
        "ym" to Regex("[0-9]{1,12}"),
        "sc" to Regex("[0-9]{1,14}"),
        "yt" to Regex("[A-Za-z0-9_-]{11}"),
        "sp" to Regex("[A-Za-z0-9]{22}"),
    )
    private val SC_PATH_RE = Regex("[A-Za-z0-9_-]{1,80}/[A-Za-z0-9_-]{1,160}")
    private val SC_NOT_TRACK_RE = Regex("^(?:discover|search|you|stations|charts)/")
    private val SC_HOST_RE = Regex("(?:www\\.|m\\.)?soundcloud\\.com")
    private val BY_RE = Regex("[A-Za-z0-9_.]{3,32}")
    private val CODE_RE = Regex("[0-9A-Za-z]{7}")
    private val COVER_HOST_RE = Regex(
        "i[0-9]?\\.sndcdn\\.com|avatars\\.yandex\\.net|i[0-9]?\\.ytimg\\.com|(?:lh[0-9]|yt[0-9])\\.googleusercontent\\.com|" +
            "i\\.scdn\\.co|[A-Za-z0-9_-]+\\.spotifycdn\\.com",
    )

    // `\s` в JS — Unicode-пробелы (в том числе NBSP и BOM); в Java по умолчанию только ASCII
    private val SPACES_RE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")

    fun validId(service: String, id: String): Boolean = ID_RE[service]?.matches(id) == true

    fun validCode(code: String): Boolean = CODE_RE.matches(code)

    fun validCover(url: String?): Boolean {
        if (url == null || url.length > COVER_MAX) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.port == HTTPS_PORT &&
            COVER_HOST_RE.matches(parsed.host)
    }

    /** Пробелы схлопнуты; длиннее 160 (в UTF-16, как в JS) — обрезаем с «…» (так же сервер `shares._clip`). */
    fun clip(text: String): String {
        val one = text.replace(SPACES_RE, " ").trim(' ')
        return if (one.length > TEXT_MAX) one.take(TEXT_MAX - 1) + "…" else one
    }

    /** «user/slug» из ссылки SoundCloud (без `?si=` и прочего); не трек — `null`. */
    fun scPath(url: String?): String? {
        val parsed = url?.toHttpUrlOrNull() ?: return null
        if (!SC_HOST_RE.matches(parsed.host)) return null
        val path = parsed.encodedPath.trim('/')
        if (!SC_PATH_RE.matches(path) || SC_NOT_TRACK_RE.containsMatchIn(path)) return null
        return path
    }

    /** YouTube — всегда целиком, иначе SoundCloud, если трек не Go+-отрывок; Яндекс и Spotify на сайте без входа — 30 с. */
    fun pickPlay(ids: Map<String, String>, scFull: Boolean): String? = when {
        "yt" in ids -> "yt"
        "sc" in ids && scFull -> "sc"
        else -> null
    }

    /** Чистые данные: лишнее и битое — прочь. Нечем делиться — `null`. */
    fun normalize(raw: ShareData): ShareData? {
        val t = clip(raw.t)
        if (t.isEmpty() || raw.src !in SERVICES) return null
        val ids = LinkedHashMap<String, String>()
        for (service in SERVICES) raw.ids[service]?.takeIf { validId(service, it) }?.let { ids[service] = it }
        return ShareData(
            t = t,
            a = clip(raw.a),
            src = raw.src,
            ids = ids,
            d = raw.d?.takeIf { it > 0 && it < DURATION_LIMIT_S },
            c = raw.c?.takeIf(::validCover),
            sl = raw.sl?.takeIf { SC_PATH_RE.matches(it) },
            play = raw.play?.takeIf { (it == "yt" || it == "sc") && it in ids },
            by = raw.by?.takeIf { BY_RE.matches(it) },
        )
    }

    /** Строка как у `JSON.stringify`: те же экранирования, одиночные суррогаты — `\udXXX`; U+2028 и DEL не трогаем. */
    private fun jsonString(text: String): String = buildString {
        append('"')
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\b' -> append("\\b")
                ch == '\u000C' -> append("\\f")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch < ' ' -> append(unicodeEscape(ch))
                ch.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    append(ch).append(text[i + 1])
                    i++
                }
                ch.isSurrogate() -> append(unicodeEscape(ch))
                else -> append(ch)
            }
            i++
        }
        append('"')
    }

    private fun unicodeEscape(ch: Char): String = "\\u" + ch.code.toString(HEX_RADIX).padStart(HEX_WIDTH, '0')

    /** Порядок полей постоянный: одинаковые данные дают одинаковую строку на всех платформах. */
    private fun serialize(data: ShareData): String {
        val parts = ArrayList<String>()
        parts += "\"v\":$VERSION"
        parts += "\"t\":${jsonString(data.t)}"
        parts += "\"a\":${jsonString(data.a)}"
        data.d?.takeIf { it != 0 }?.let { parts += "\"d\":$it" }
        data.c?.let { parts += "\"c\":${jsonString(it)}" }
        parts += "\"src\":${jsonString(data.src)}"
        val ids = SERVICES.mapNotNull { s -> data.ids[s]?.let { "${jsonString(s)}:${jsonString(it)}" } }
        parts += "\"ids\":{${ids.joinToString(",")}}"
        data.sl?.let { parts += "\"sl\":${jsonString(it)}" }
        data.play?.let { parts += "\"play\":${jsonString(it)}" }
        data.by?.let { parts += "\"by\":${jsonString(it)}" }
        return "{${parts.joinToString(",")}}"
    }

    private fun base64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    /** Данные для хэша: слишком длинное — без обложки. Нечем делиться — `null`. */
    fun encode(data: ShareData): String? {
        val clean = normalize(data) ?: return null
        val full = base64Url(serialize(clean))
        if (full.length <= MAX_LENGTH || clean.c == null) return full
        return base64Url(serialize(clean.copy(c = null)))
    }

    private fun prefix(lang: String): String = if (lang.isEmpty() || lang == "ru") "" else "/$lang"

    /** Длинная ссылка. Не русский — `/en/t/#…` и т. п., чтобы друг открыл страницу на твоём языке. */
    fun url(data: ShareData, lang: String = "ru"): String? = encode(data)?.let { "$SITE${prefix(lang)}/t/#$it" }

    /** Тело `POST /api/share`: тот же JSON, что в хэше, без ника (его сервер берёт из сессии). */
    fun body(data: ShareData): String? = normalize(data)?.let { serialize(it.copy(by = null)) }

    fun bodyJson(data: ShareData): JsonElement? = body(data)?.let(SonarJson::parseToJsonElement)

    /** Короткая ссылка по коду сервера; битый код — `null`. */
    fun shortUrl(code: String, lang: String = "ru"): String? =
        if (validCode(code)) "$SITE${prefix(lang)}/t/$code" else null

    private fun splitRef(ref: String): Pair<String, String>? {
        val i = ref.indexOf(':')
        return if (i < 0) null else ref.substring(0, i) to ref.substring(i + 1)
    }

    /** Трек → данные ссылки. Локальный файл, VK и чужие ref — `null` (делиться нечем). */
    fun data(track: Track): ShareData? {
        val (src, id) = splitRef(track.ref) ?: return null
        if (src !in SERVICES || !validId(src, id)) return null
        val ids = mapOf(src to id)
        return ShareData(
            t = track.title,
            a = track.artist,
            src = src,
            ids = ids,
            // Math.round(ms / 1000) на целых — это (ms + 500) / 1000
            d = if (track.durationMs > 0) (track.durationMs + MS_PER_SECOND / 2) / MS_PER_SECOND else null,
            c = track.coverUrl?.takeIf(::validCover),
            sl = if (src == "sc") scPath(track.url) else null,
            play = pickPlay(ids, scFull = false),
        )
    }

    /** Длинная ссылка на трек; нечем делиться — `null`. */
    fun longLink(track: Track, lang: String): String? = data(track)?.let { url(it, lang) }
}

/** Как получена ссылка: от этого зависит тост («Ссылка скопирована» или честное «короткую не получили»). */
enum class ShareLinkKind {
    /** Код пришёл от сервера. */
    Short,

    /** Сервер не спрашивали (офлайн-режим, не вошли): длинная ссылка — всё, что есть, а не неудача. */
    Long,

    /** Спрашивали, но не вышло (ошибка, битый код, дольше [ShareLinks.QUICK_WAIT_MS]): длинная вместо короткой. */
    LongAfterFailure,
}

class QuickLink(val url: String, val kind: ShareLinkKind)

/** Ответ `POST /api/share`. */
@Serializable
private class ShareAnswer(val code: String)

/** Спросить код у сервера Sonar: `POST /share` с телом из [ShareLinkCodec.bodyJson]. Бросает [com.folzy.sonar.core.account.ApiError]. */
suspend fun ApiClient.requestShareCode(body: JsonElement): String =
    send("POST", "share", ShareAnswer.serializer(), body = body).code

typealias ShareCodeGetter = suspend (JsonElement) -> String

/**
 * Кто делится: [userId] — на момент нажатия (`null` — не вошёл: кэш не читаем и не пишем); [currentUserId] — кто в аккаунте
 * сейчас: код, пришедший после выхода или смены аккаунта, в кэш не попадает (как `ShareWho` на ПК).
 */
class ShareWho(val userId: String?, val currentUserId: () -> String? = { userId })

/**
 * `"$userId:$ref"` → код короткой ссылки; живёт до перезапуска или выхода из аккаунта ([clear]). Код у сервера стабилен по
 * `src` + id, но принадлежит аккаунту: у другого пользователя кэш не читаем и не пишем.
 */
class ShareCodeCache {
    private val codes = ConcurrentHashMap<String, String>()

    private fun key(userId: String, ref: String) = "$userId:$ref"

    /** Не вошёл ([userId] `null`) — кэша нет. */
    fun get(userId: String?, ref: String): String? = userId?.let { codes[key(it, ref)] }

    /** Кладёт только настоящий код (7 знаков base62) и только для вошедшего; `true` — положили. */
    fun put(userId: String?, ref: String, code: String): Boolean {
        if (userId == null || !ShareLinkCodec.validCode(code)) return false
        codes[key(userId, ref)] = code
        return true
    }

    fun clear() = codes.clear()
}

/**
 * Быстрая ссылка для «Поделиться» и «Копировать ссылку» — как `quickShareLink` на ПК: код из кэша — сразу; иначе спрашиваем
 * сервер не дольше [QUICK_WAIT_MS], потом — длинная ссылка. Запрос не обрывается по таймауту: пришёл позже — код всё равно
 * ложится в кэш (если аккаунт тот же), и повторное «Скопировать» отдаст короткую сразу. [scope] живёт дольше экрана (запрос
 * не должен гибнуть вместе с меню).
 */
class ShareLinks(private val scope: CoroutineScope, private val cache: ShareCodeCache = ShareCodeCache(),
                 private val note: (String) -> Unit = {}) {

    /** Выход из аккаунта: коды прежнего пользователя забываем. */
    fun clearCodes() = cache.clear()

    private fun store(who: ShareWho, ref: String, code: String) {
        if (who.userId == null || who.currentUserId() != who.userId) return
        cache.put(who.userId, ref, code)
    }

    /**
     * [getCode] `null` — сервер недоступен (офлайн, не вошли): длинная ссылка сразу, без сети. Нечем делиться (локальный
     * файл) — `null`.
     */
    suspend fun quick(
        track: Track,
        lang: String,
        getCode: ShareCodeGetter?,
        who: ShareWho,
        wait: Long = QUICK_WAIT_MS,
    ): QuickLink? {
        val data = ShareLinkCodec.data(track) ?: return null
        cache.get(who.userId, track.ref)?.let { code -> ShareLinkCodec.shortUrl(code, lang) }
            ?.let { return QuickLink(it, ShareLinkKind.Short) }
        val long = ShareLinkCodec.url(data, lang) ?: return null
        if (getCode == null) {
            note(if (who.userId == null) "signed-out" else "offline-or-unavailable")
            return QuickLink(long, ShareLinkKind.Long)
        }
        val body = ShareLinkCodec.bodyJson(data) ?: return null
        val request = scope.async {
            try {
                getCode(body).takeIf(ShareLinkCodec::validCode)?.also { store(who, track.ref, it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val answer = withTimeoutOrNull(wait) { Result.success(request.await()) }
        val short = answer?.getOrNull()?.let { ShareLinkCodec.shortUrl(it, lang) }
        if (short != null) return QuickLink(short, ShareLinkKind.Short)
        note(if (answer == null) "timeout" else "error")
        return QuickLink(long, ShareLinkKind.LongAfterFailure)
    }

    companion object {
        /** Сколько ждём код от сервера, потом — длинная ссылка. */
        const val QUICK_WAIT_MS = 1500L

        /** Общий на приложение: кэш кодов один. */
        val shared: ShareLinks by lazy { ShareLinks(CoroutineScope(SupervisorJob() + Dispatchers.IO), note = { android.util.Log.i("SonarShare", "long link / $it") }) }
    }
}
