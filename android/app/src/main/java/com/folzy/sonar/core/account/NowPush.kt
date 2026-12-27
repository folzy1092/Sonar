package com.folzy.sonar.core.account

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.FallbackVia
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.RepeatMode
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// «Сейчас играет» на сервере (SERVER_PROMPT этап 5, API.md §5 и §7) — порт `ios/Sonar/Core/Account/NowPush.swift`
// (на ПК — `now_push.rs`): снимок плеера уходит `PUT /player/state` вместе с названием трека, из этого сервер собирает
// `GET /oauth/now` для selfbot. **Тело и повторы менять во всех местах: iOS, Windows, Android.**
// Аккаунта Sonar на Android ещё нет (A4): пока `NowPushGate.sender == null`, ничего не уходит.

/** Откуда `NowPusher` берёт отправку и ключи устройства. Пока аккаунта нет (A4) — пусто, и ничего не шлём. */
object NowPushGate {
    /** `device.platform` для `/auth/…` (API.md §1) — Android-клиент называется так. */
    const val PLATFORM = "android"

    /** Как отправить тело `PUT /player/state`; `null` — не вошли в аккаунт. Бросает при отказе (см. [NowPushHttpError]). */
    @Volatile
    var sender: (suspend (NowPush.State) -> Unit)? = null

    /** `device_id` этого устройства; `null` — аккаунта нет. */
    @Volatile
    var deviceId: String? = null
}

object NowPush {
    /** Очередь серверу — окном вокруг текущего трека: длинная волна иначе не влезет в 64 КБ `PlayerState`. */
    const val QUEUE_BEFORE = 50
    const val QUEUE_MAX = 200

    /**
     * Что показать в `/oauth/now`: таблицу `tracks` на сервере наполняют только серверные записи и синк. Неизвестные
     * обложка и длина не уходят вовсе (`null` не пишется), а не пустой строкой и нулём — бот покажет «не знаю», а не «0:00».
     */
    @Serializable
    data class Meta(
        val title: String,
        val artist: String,
        @SerialName("cover_url") val coverUrl: String? = null,
        @SerialName("duration_ms") val durationMs: Int? = null,
        /** Альбом — для чарта альбомов на сервере (charts.py); пустой не шлём. */
        val album: AlbumRef? = null,
        /** Ссылка выбранного трека на его сервисе (`Track.url`), только `https://`; нет — не шлём (`/oauth/now` → `track.url`). */
        val url: String? = null,
    )

    /**
     * Звук идёт с другого сервиса (фолбэк): `source` — сервис, откуда играет (`sc|ym|yt|sp|vk|local`), `url` — ссылка на
     * нём, если известна (docs/API.md, PlayerState). Верхний уровень тела, не в `track`.
     */
    @Serializable
    data class Played(val source: String, val url: String? = null)

    /** `PlayerState` из API.md §5 (+ необязательный `track`). Ключи JSON — как у Swift `Encodable`. */
    @Serializable
    data class State(
        @SerialName("device_id") val deviceId: String,
        val ref: String? = null,
        val context: String? = null,
        @SerialName("is_playing") val isPlaying: Boolean,
        @SerialName("position_ms") val positionMs: Long,
        val queue: List<String>,
        @SerialName("queue_index") val queueIndex: Int? = null,
        /** Вся длина очереди — другое устройство напишет «и ещё N треков» про то, что в окно не влезло. */
        @SerialName("queue_total") val queueTotal: Int = 0,
        val shuffle: Boolean,
        @SerialName("repeat") val repeatMode: String,
        @SerialName("client_ts") val clientTs: Long,
        val track: Meta? = null,
        val played: Played? = null,
    )

    /**
     * Снимок плеера → тело. Ничего не играет (`null` или пустая очередь) — `ref` пустой, сервер покажет «остановлено».
     * Очередь у нас уже в порядке игры, `pos` — индекс текущего в ней. Длину, которую узнал сам плеер
     * (`PlaybackState.durationMs`), берём, если в карточке трека её нет.
     */
    fun state(snap: PlaybackState?, deviceId: String, nowMs: Long, played: Played? = null): State {
        val current = snap?.current
        if (snap == null || current == null) {
            return State(
                deviceId = deviceId, isPlaying = false, positionMs = 0, queue = emptyList(), shuffle = false,
                repeatMode = RepeatMode.Off.raw, clientTs = nowMs,
            )
        }
        val refs = snap.queue.map { it.ref }
        val pos = snap.pos.coerceIn(0, maxOf(0, refs.size - 1))
        val start = maxOf(0, pos - QUEUE_BEFORE)
        val window = refs.subList(start, minOf(refs.size, start + QUEUE_MAX))
        return State(
            deviceId = deviceId,
            ref = current.ref,
            context = snap.context?.takeIf { it.isNotEmpty() },
            isPlaying = snap.isPlaying,
            positionMs = maxOf(0L, snap.positionMs),
            queue = window,
            queueIndex = pos - start,
            queueTotal = refs.size,
            shuffle = snap.shuffle,
            repeatMode = snap.repeat.raw,
            clientTs = nowMs,
            track = meta(current, playerDurationMs = snap.durationMs.toInt()),
            played = played,
        )
    }

    /**
     * `played` для тела: трек играет с другого сервиса — [via] (`FallbackState.route`). Ссылка — из карточки замены (`via.url`,
     * только https), из id адрес не строится. Нет замены или она на том же сервисе, что трек, — `null`.
     */
    fun played(ref: String?, via: FallbackVia?): Played? {
        if (ref == null || via == null) return null
        val own = ServiceRegistry.serviceOf(ref)
        if (via.service == own) return null
        return Played(source = via.service.raw, url = httpsUrl(via.url))
    }

    /** Ссылку серверу шлём только https: остальное он всё равно отбросит. */
    fun httpsUrl(url: String?): String? = url?.takeIf { it.startsWith(HTTPS_PREFIX) }

    private const val HTTPS_PREFIX = "https://"

    /** Карточка трека для сервера: длина — из трека, иначе из плеера, иначе не шлём; пустая обложка — не шлём. */
    fun meta(track: Track, playerDurationMs: Int): Meta {
        val duration = if (track.durationMs > 0) track.durationMs else playerDurationMs
        val album = track.album?.takeIf { it.ref.isNotEmpty() && it.title.isNotBlank() }
        return Meta(
            title = track.title,
            artist = track.artist,
            coverUrl = track.coverUrl?.takeIf { it.isNotEmpty() },
            durationMs = duration.takeIf { it > 0 },
            album = album,
            url = httpsUrl(track.url),
        )
    }
}

/** Когда слать новый снимок: смена трека, паузы, очереди, перемотка — сразу; пока играет — раз в 10 с (как `saveSnapshot` на iPhone). */
class NowPushTrigger(
    private val heartbeatMs: Long = HEARTBEAT_MS,
    private val seekJumpMs: Long = SEEK_JUMP_MS,
) {
    private data class Key(
        val ref: String?,
        val isPlaying: Boolean,
        val isLoading: Boolean,
        val pos: Int,
        val shuffle: Boolean,
        val repeat: RepeatMode,
        val context: String?,
    )

    private var key: Key? = null
    private var queue: List<Track>? = null
    private var lastPositionMs = 0L
    private var lastAtMs = 0L
    private var lastPlaying = false

    /** Нужно ли слать это состояние; `true` запоминает его как отправленное. Звать из одного потока. */
    fun shouldPush(state: PlaybackState, nowMs: Long): Boolean {
        if (!privateListening.publicSince(state.visibilityMark)) return false
        val next = Key(
            state.current?.ref, state.isPlaying, state.isLoading, state.pos, state.shuffle, state.repeat, state.context,
        )
        // очередь только что поднята из снимка, человек ничего не делал: серверу нечего сообщать (затёрло бы чужое «играет»)
        if (state.fromSnapshot) return false
        // пустой плеер на старте — не «остановлено»: это затёрло бы то, что играет на другом устройстве
        if (key == null && next.ref == null) return false
        // очередь — тот же список, пока сервис её не перестроил (перемешивание, новая очередь): сравнение по ссылке
        val changed = key != next || queue !== state.queue
        val expected = lastPositionMs + if (lastPlaying) nowMs - lastAtMs else 0L
        val sought = abs(state.positionMs - expected) > seekJumpMs
        val beat = state.isPlaying && nowMs - lastAtMs >= heartbeatMs
        if (!changed && !sought && !beat) return false
        key = next
        queue = state.queue
        lastPositionMs = state.positionMs
        lastAtMs = nowMs
        lastPlaying = state.isPlaying
        return true
    }

    companion object {
        const val HEARTBEAT_MS = 10_000L
        const val SEEK_JUMP_MS = 2_000L
    }
}

/**
 * Как уходит «сейчас играет» — для «Системы» и журнала: когда ушло в последний раз и что мешает. Ни токена, ни тела здесь нет.
 * Времена — миллисекунды Unix.
 */
data class NowPushStatus(
    val lastOk: Long? = null,
    val lastError: String? = null,
    val lastErrorAt: Long? = null,
    /** Сколько попыток подряд не ушло (0 — всё ушло). */
    val failures: Int = 0,
) {
    /** Подпись для «Общее → Синхронизация»; ничего не отправляли — null (строки нет). */
    fun line(time: (Long) -> String): String? {
        val reason = lastError
        if (failures > 0 && reason != null) {
            val ok = lastOk ?: return t("Не уходит: {reason}", mapOf("reason" to t(reason)))
            return t("Не уходит: {reason} · последний раз в {time}", mapOf("reason" to t(reason), "time" to time(ok)))
        }
        return lastOk?.let { t("Отправлено в {time}", mapOf("time" to time(it))) }
    }
}

/** Состояние отправки — его показывает «Общее → Синхронизация» (на iPhone — `NowPushMonitor`). */
object NowPushMonitor {
    private val current = MutableStateFlow(NowPushStatus())
    val status: StateFlow<NowPushStatus> = current.asStateFlow()

    fun publish(status: NowPushStatus) {
        current.value = status
    }
}

/** Отказ сервера на `PUT /player/state`: код ответа и `code` из тела; `code == "network"` — не дошли до сервера. */
class NowPushHttpError(val status: Int, val code: String, message: String = "", val detail: String? = null) : Exception(message)

/**
 * Отправка по одной: пока идёт запрос, новые состояния копятся, и уходит только последнее — старое не перетрёт новое.
 * Не ушло (нет сети, 429, 5xx) — повтор того же, самого свежего состояния через 5 / 15 / 30 / 60 с, пока не уйдёт или не
 * придёт новое: на паузе снимков нет, и без повтора сервер держал бы прошлое состояние часами. Новое состояние уходит
 * сразу, не дожидаясь повтора. Офлайн-режим и состояние старше [STALE_MS] не повторяются: старое перетёрло бы живое
 * состояние с другого устройства. Повторы идут в `scope` приложения (сервис плеера держит процесс живым).
 */
class NowPusher(
    private val scope: CoroutineScope,
    /** Ждать секунды; отмена бросает. */
    private val sleep: suspend (Double) -> Unit = { delay((it * MS_PER_SECOND).toLong()) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val publish: (NowPushStatus) -> Unit = NowPushMonitor::publish,
    private val offline: () -> Boolean = { OfflineFlag.isOn },
    /** В журнал: первая неудача подряд, смена причины, успех после неудач. Без значений и адресов. */
    private val log: (String) -> Unit = {},
) {
    private class Pending(val state: NowPush.State, val send: suspend (NowPush.State) -> Unit)

    private val lock = Any()
    private var pending: Pending? = null
    private var sending = false
    private var attempt = 0
    private var retry: kotlinx.coroutines.Job? = null

    /** Номер ждущего повтора: проснулся не тот (его уже сменили) — молчит. */
    private var retryId = 0

    @Volatile
    var status = NowPushStatus()
        private set

    /** Ждёт ли повтор — для тестов. */
    val isRetrying: Boolean get() = synchronized(lock) { retry != null }

    suspend fun submit(state: NowPush.State, send: suspend (NowPush.State) -> Unit) {
        synchronized(lock) {
            pending = Pending(state, send)
            // новое состояние — сразу, ждущий повтор больше не нужен
            retry?.cancel()
            retry = null
        }
        drain()
    }

    private suspend fun drain() {
        synchronized(lock) {
            if (sending) return
            sending = true
        }
        var finished = false
        try {
            while (true) {
                val job = synchronized(lock) {
                    pending.also {
                        pending = null
                        if (it == null) {
                            sending = false
                            finished = true
                        }
                    }
                } ?: return
                try {
                    job.send(job.state)
                    succeeded()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    failed(e)
                    if (!retryable(e)) continue
                    if (requeue(job)) {
                        finished = true
                        return
                    }
                }
            }
        } finally {
            if (!finished) synchronized(lock) { sending = false }
        }
    }

    /** Поставить повтор того же состояния; `false` — повтор не нужен (пришло новое, офлайн, состояние устарело). */
    private fun requeue(job: Pending): Boolean = synchronized(lock) {
        // пока шёл запрос, пришло новое — уйдёт следующим шагом цикла
        if (pending != null) return false
        // офлайн или состояние уже старое — не повторяем: новое придёт само со следующим снимком
        if (offline() || isStale(job.state)) return false
        pending = job
        scheduleRetry()
        sending = false
        true
    }

    private fun scheduleRetry() {
        val delaySeconds = RETRY_DELAYS[minOf(attempt, RETRY_DELAYS.size - 1)]
        attempt += 1
        retryId += 1
        val id = retryId
        retry = scope.launch {
            sleep(delaySeconds)
            retryNow(id)
        }
    }

    private suspend fun retryNow(id: Int) {
        val proceed = synchronized(lock) {
            // отменённый или сменённый другим повтор не шлёт: его состояние уже ушло или ушло новое
            if (id != retryId || retry == null) return
            retry = null
            val waiting = pending
            if (offline() || (waiting != null && isStale(waiting.state))) {
                pending = null
                false
            } else {
                true
            }
        }
        if (proceed) drain()
    }

    private fun isStale(state: NowPush.State): Boolean = clock() - state.clientTs > STALE_MS

    private fun succeeded() {
        if (status.failures > 0) log("«сейчас играет» ушло после ${status.failures + 1} попыток")
        attempt = 0
        status = status.copy(lastOk = clock(), failures = 0)
        publish(status)
    }

    private fun failed(error: Exception) {
        val reason = describe(error)
        // первая неудача подряд и смена причины — в журнал; каждую попытку не пишем
        if (status.failures == 0 || status.lastError != reason) {
            val next = if (retryable(error)) RETRY_DELAYS[minOf(attempt, RETRY_DELAYS.size - 1)].toInt() else null
            log("«сейчас играет» не ушло: $reason" + (next?.let { ", повтор через $it с" } ?: ""))
        }
        status = status.copy(failures = status.failures + 1, lastError = reason, lastErrorAt = clock())
        publish(status)
    }

    companion object {
        val RETRY_DELAYS: List<Double> = listOf(5.0, 15.0, 30.0, 60.0)

        /** Состояние старше этого не повторяем (мс). */
        const val STALE_MS = 5 * 60 * 1000L

        private const val MS_PER_SECOND = 1000
        private const val HTTP_TOO_MANY = 429
        private const val HTTP_SERVER_ERROR = 500
        private const val NETWORK = "нет связи"

        /** Повторять ли: нет сети, лимит, сервер лёг. 401 и прочие отказы — нет (выход из аккаунта ловит синк). */
        fun retryable(error: Throwable): Boolean {
            if (error !is NowPushHttpError) return true
            return error.code == "network" || error.status == HTTP_TOO_MANY || error.status >= HTTP_SERVER_ERROR
        }

        /** Причина коротко: «HTTP 429», «нет связи» — без адреса, токена и тела. */
        fun describe(error: Throwable): String = when {
            error is NowPushHttpError && error.code == "network" -> error.detail ?: NETWORK
            error is NowPushHttpError -> "HTTP ${error.status}"
            error is IOException -> NETWORK
            else -> error.javaClass.simpleName
        }
    }
}
