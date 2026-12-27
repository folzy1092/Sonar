package com.folzy.sonar.core.share

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.string
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement

// «Плейлист по ссылке» — порт iPhone `Core/Share/ListShare.swift` (ссылка, снимок) и `ShareLinkClient.openList`, на ПК —
// `windows/src/lib/list-share.ts`. Ссылка `try-sonar.ru[/язык]/p/<код>` или `sonar://playlist/<код>` → снимок
// `GET /api/share/p/<код>` (docs/API.md «Плейлист и альбом по ссылке») → экран `SharedListScreen`. Правила разбора ссылки
// и снимка — **менять во всех местах: iOS, Windows, Android**; общий пример — `site/src/lib/list-share.fixture.json`
// (`links`, `snapshots`). Исходящая карточка — PublicPlaylist.

/** Строка трека в снимке: то, что видно на странице сайта и в предпросмотре. */
data class SharedItem(
    val ref: String,
    val title: String,
    val artist: String,
    val durationMs: Int? = null,
    val coverUrl: String? = null,
)

/** Снимок с сервера: [by] — ник автора (его ставит сервер), [total] — сколько треков было в оригинале, если показаны не все. */
data class SharedSnapshot(
    val kind: String,
    val name: String,
    val tracks: List<SharedItem>,
    val artist: String? = null,
    val cover: String? = null,
    val total: Int? = null,
    val by: String? = null,
) {
    val isAlbum: Boolean get() = kind == "album"

    /** Сколько треков в оригинале, если показаны не все. */
    val cutTotal: Int? get() = total?.takeIf { it > tracks.size }
}

/** Чем кончилось открытие `/p/<код>`: снимок, такого кода нет, офлайн-режим или сервер не ответил. */
sealed interface SharedOpened {
    data class Ready(val snapshot: SharedSnapshot) : SharedOpened

    /** Кода нет (отозван, истёк или код неверной формы). */
    data object Missing : SharedOpened

    data object Offline : SharedOpened

    data object Failed : SharedOpened
}

object SharedList {
    const val TRACKS_MAX = 200
    private const val MAX_DURATION_MS = 6 * 3600 * 1000.0
    private const val TOTAL_LIMIT = 1e9

    /** `sonar:p/<код>` — источник копии: второе «Сохранить к себе» не плодит плейлист молча. */
    fun source(code: String): String = "sonar:p/$code"

    // как `ListShare.code(from:)` iPhone и `links` примера: сайт (с www, с языком, со слэшем, с `?…`/`#…`) или `sonar://playlist/`
    private val LINK_RE = Regex(
        "^(?:(?:https?://)?(?:www\\.)?try-sonar\\.ru(?:/[a-z]{2})?/p/|sonar://playlist/)([0-9A-Za-z]{7})/?(?:[?#].*)?$",
    )
    private val BY_RE = Regex("[A-Za-z0-9_.]{3,32}")

    /** Код из `try-sonar.ru[/язык]/p/<код>` или `sonar://playlist/<код>`; чужой хост, `/t/…`, кривой код — `null`. */
    fun codeFromLink(input: String): String? {
        val one = input.trim()
        return LINK_RE.matchEntire(one)?.groupValues?.get(1)?.takeIf(ShareLinkCodec::validCode)
    }

    /** Ссылка на плейлист для сайта: русский — без языка. Битый код — `null`. */
    fun url(code: String, lang: String = "ru"): String? {
        if (!ShareLinkCodec.validCode(code)) return null
        return "${ShareLinkCodec.SITE}${if (lang == "ru") "" else "/$lang"}/p/$code"
    }

    internal fun shareRef(ref: String?): String? {
        if (ref == null) return null
        val cut = ref.indexOf(':')
        if (cut <= 0) return null
        val service = ref.substring(0, cut)
        val id = ref.substring(cut + 1)
        if (service !in ShareLinkCodec.SERVICES || !ShareLinkCodec.validId(service, id)) return null
        return "$service:$id"
    }

    /** Годная строка или `null`: ref сервиса, который умеет страница трека, и непустое название. */
    private fun item(raw: JsonElement): SharedItem? {
        val ref = shareRef(raw["ref"].string) ?: return null
        val title = ShareLinkCodec.clip(raw["title"].string.orEmpty())
        if (title.isEmpty()) return null
        val ms = raw["duration_ms"].number?.takeIf { it > 0 && it < MAX_DURATION_MS }
        return SharedItem(
            ref = ref,
            title = title,
            artist = ShareLinkCodec.clip(raw["artist"].string.orEmpty()),
            durationMs = ms?.roundToInt(),
            coverUrl = raw["cover_url"].string?.takeIf(ShareLinkCodec::validCover),
        )
    }

    /** Один трек — одна строка: повтор того же ref выпадает, первый остаётся. */
    private fun uniqueRefs(list: List<SharedItem>): List<SharedItem> {
        val seen = HashSet<String>()
        return list.filter { seen.add(it.ref) }
    }

    /** Ответ сервера → чистый снимок (сервер мог поменяться — форме не доверяем). Нет вида, имени или годных треков — `null`. */
    fun snapshot(raw: JsonElement): SharedSnapshot? {
        val kind = raw["kind"].string?.takeIf { it == "playlist" || it == "album" } ?: return null
        val name = ShareLinkCodec.clip(raw["name"].string.orEmpty())
        val tracks = uniqueRefs(raw["tracks"].items.take(TRACKS_MAX * 2).mapNotNull(::item)).take(TRACKS_MAX)
        if (name.isEmpty() || tracks.isEmpty()) return null
        val total = raw["total"].number?.takeIf { it == Math.rint(it) && it > tracks.size && it < TOTAL_LIMIT }?.toInt()
        return SharedSnapshot(
            kind = kind,
            name = name,
            tracks = tracks,
            artist = ShareLinkCodec.clip(raw["artist"].string.orEmpty()).ifEmpty { null },
            cover = raw["cover"].string?.takeIf(ShareLinkCodec::validCover),
            total = total,
            by = raw["by"].string?.takeIf { BY_RE.matches(it) },
        )
    }

    /** Строки снимка → треки приложения (плеер и «Сохранить к себе»). */
    fun tracks(snapshot: SharedSnapshot): List<Track> = snapshot.tracks.map {
        Track(ref = it.ref, title = it.title, artist = it.artist, durationMs = it.durationMs ?: 0, coverUrl = it.coverUrl)
    }

    /**
     * Открыть `/p/<код>` (`ShareLinkClient.openList`): офлайн — [SharedOpened.Offline] без запроса, код неверной формы —
     * [SharedOpened.Missing] без запроса, 403, 404 и 410 — [SharedOpened.Missing], любая другая ошибка и непонятный ответ — [SharedOpened.Failed].
     */
    suspend fun open(code: String, offline: Boolean, fetch: suspend (String) -> JsonElement): SharedOpened {
        if (offline) return SharedOpened.Offline
        if (!ShareLinkCodec.validCode(code)) return SharedOpened.Missing
        return try {
            snapshot(fetch(code))?.let { SharedOpened.Ready(it) } ?: SharedOpened.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiError) {
            if (e.status in unavailable) SharedOpened.Missing else SharedOpened.Failed
        }
    }

    private val unavailable = setOf(403, 404, 410)

    /** Проверка доступности без повторного чтения содержимого и без нового открытия ссылки. */
    internal suspend fun watch(code: String, resume: Boolean, show: () -> Unit, head: suspend (String) -> Unit): SharedOpened? {
        if (!ShareLinkCodec.validCode(code)) return SharedOpened.Missing
        var visible = false
        if (!resume) { show(); visible = true }
        while (true) {
            if (visible) delay(60_000)
            try {
                head(code)
            } catch (e: ApiError) {
                if (e.status == 405) {
                    if (!visible) show()
                    return null
                }
                return if (e.status in unavailable) SharedOpened.Missing else SharedOpened.Failed
            }
            if (!visible) { show(); visible = true }
        }
    }
}

/** `GET /share/p/<код>` — снимок без входа (страница публичная); код проверен [SharedList.open]. */
suspend fun ApiClient.fetchSharedList(code: String): JsonElement =
    send("GET", "share/p/$code", JsonElement.serializer())

/** Счётчик «сохранили» у популярных «Вместе»: `POST /share/p/<код>/saved`, лучшее усилие — сбой не мешает сохранению. */
suspend fun ApiClient.markSharedSaved(code: String) {
    if (!ShareLinkCodec.validCode(code)) return
    try {
        call("POST", "share/p/$code/saved")
    } catch (e: CancellationException) {
        throw e
    } catch (_: ApiError) {
        // счётчик — не главное
    }
}

/**
 * Ссылка на плейлист, которой открыли приложение, ждёт здесь, пока корень не покажет экран: пока не вошли, корня нет
 * (ворота входа), и ссылка не пропадает. Корень забирает её [take] и открывает `SharedListScreen`.
 */
object SharedListInbox {
    private val waiting = MutableStateFlow<String?>(null)

    val pending: StateFlow<String?> = waiting.asStateFlow()

    /** Принять код из ссылки; кривой — молча игнорируем. */
    fun offer(code: String) {
        if (ShareLinkCodec.validCode(code)) waiting.value = code
    }

    /** Забрать код (корень открыл экран); [code] — тот, что видел забирающий, чтобы не стереть более свежий. */
    fun take(code: String) {
        waiting.compareAndSet(code, null)
    }
}
