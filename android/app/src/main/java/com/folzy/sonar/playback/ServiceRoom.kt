package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomOverlap
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomGeneration
import com.folzy.sonar.core.rooms.RoomLocal
import com.folzy.sonar.core.rooms.RoomOpen
import com.folzy.sonar.core.rooms.RoomPlayer
import com.folzy.sonar.core.rooms.RoomRules

// Комната со стороны плеера (docs/ROOMS.md §2): правила «в комнате» и `RoomPlayer` поверх `PlaybackService`.
// Порт iPhone `PlaybackEngine` (`inRoom`, `roomRate`, `pausedOutsideRoom`, `setRoomRate`, `pauseForRoom`, `releaseRoomHold`,
// `endRoom`) и `extension PlaybackEngine: RoomPlayer` (`ios/Sonar/Core/Rooms/RoomPlayback.swift`). **Менять в обоих местах.**
// Что делает «в комнате» сервис (контекст очереди `room:<id>`, `RoomContext.isRoom`): повтор не работает (`RoomRules.loop`),
// Волна и «похожие» к очереди не дописываются, свои скорость и тон не действуют (`RoomSound`), пульт ПК play комнаты не
// перехватывает (`PlaybackCommands.play`), подпись — «Комната» (`PlaybackState.contextLabel`). Комната
// в снимок очереди не пишется (`ServiceSnapshot`), а контекст `room:` при восстановлении срезается `RoomRules.restoredContext`.

/** К общей скорости применяется поправка дрейфа. Эквалайзер остаётся личным, тон не меняется. */
internal object RoomSound {
    fun effective(state: SoundState, inRoom: Boolean, roomRate: Float?): SoundState {
        if (!inRoom) return state
        val rate = RoomRules.rate(own = state.rate.toFloat(), inRoom = true, roomRate = roomRate).toDouble()
        return state.copy(rate = rate, pitch = 0.0, pitchLinked = false, deckRate = null)
    }
}

/**
 * Состояние комнаты внутри сервиса: скорость подстройки и «пауза не от комнаты» (`pausedOutsideRoom`). Без Android и
 * ExoPlayer — переходы флага гоняют тесты. Всё — с главного потока.
 */
internal class ServiceRoom {
    private data class Personal(val account: String, val generation: Long, val queue: RestoredQueue)
    private var personal: Personal? = null

    /** Сохраняем порядок и секунду единожды до подмены личной очереди первым треком комнаты. */
    fun remember(account: String, generation: Long, queue: RestoredQueue) {
        personal = if (!RoomContext.isRoom(queue.context) && queue.pos in queue.order.indices) {
            Personal(account, generation, queue)
        } else null
    }

    fun forget() {
        personal = null
    }

    fun takePersonal(account: String, generation: Long): RestoredQueue? {
        val saved = personal
        forget()
        val queue = saved?.takeIf { it.account == account && it.generation == generation }?.queue ?: return null
        // При смене режима не делаем ранее скрытую сессию доступной для истории или передачи.
        return if (privateListening.publicSince(queue.visibilityMark)) queue else queue.copy(visibilityMark = null)
    }

    /** Общая скорость с поправкой синхронизации. */
    var rate: Float? = null
        private set

    /**
     * Пауза не от комнаты: кнопка, уведомление, гарнитура, потеря фокуса. Пока она стоит, комната плеер не возобновляет
     * (иначе её секундный тик отменял бы эти паузы); снимает новое состояние комнаты или play самого человека.
     */
    var pausedOutside = false
        private set

    private var pausingForRoom = false

    /** Скорость подстройки поменялась? */
    fun setRate(value: Float?): Boolean {
        if (value == rate) return false
        rate = value
        return true
    }

    /** Новая очередь или play: флаг снят (на iPhone `play` и `resume` обнуляют его). */
    fun release() {
        pausedOutside = false
    }

    /**
     * Играть / пауза поменялись (ExoPlayer или «желание» во время загрузки). Пауза в комнате не по воле комнаты — это
     * пауза пользователя (кнопка, гарнитура, фокус); play флаг снимает. [inRoom] ложь — флаг не нужен.
     */
    fun onPlayWanted(play: Boolean, inRoom: Boolean) {
        if (pausingForRoom) return
        pausedOutside = if (play) false else inRoom || pausedOutside
    }

    /** Пауза по воле комнаты: [pause] выполняется, не ставя флаг; после неё флаг снят. */
    fun pauseForRoom(pause: () -> Unit) {
        pausingForRoom = true
        try {
            pause()
        } finally {
            pausingForRoom = false
        }
        pausedOutside = false
    }

    /** Вышли из комнаты: подстройка скорости не нужна. */
    fun end() {
        rate = null
    }
}

/**
 * `RoomPlayer` на движке Android: состояние берёт из `PlaybackService.state`, команды шлёт через [PlaybackCommands]
 * на главном потоке. [ensureService] поднимает сервис через `PlayerController`. Только открытие трека ждёт
 * запуска сервиса. Подстройка скорости и транспорт относятся к уже открытой комнате.
 *
 * Позиция: `state.positionMs` обновляется раз в 0,5 с, а допуск рассинхрона — 250 мс (`RoomSync.OK_MS`), поэтому
 * [local] берёт живую позицию ExoPlayer ([livePosition]; на главном потоке при поднятом сервисе), иначе — из состояния.
 */
class ServiceRoomPlayer(
    private val state: () -> PlaybackState = { PlaybackService.state.value },
    private val livePosition: () -> Long? = { PlaybackCommands.livePositionMs() },
    private val ensureService: () -> Unit = {},
) : RoomPlayer {
    override val generation: RoomGeneration get() = PlaybackCommands.roomGeneration

    override fun local(inRoom: String): RoomLocal? {
        val now = state()
        if (now.context != RoomContext.of(inRoom)) return null
        return RoomLocal(
            ref = now.current?.ref,
            positionMs = livePosition() ?: now.positionMs,
            durationMs = now.durationMs,
            playing = now.isPlaying,
        )
    }

    override val isOpening: Boolean get() = state().isLoading

    /**
     * Трек комнаты в плеер. Если мы на главном потоке и сервис поднят — открываем сразу и честно отвечаем, взял ли плеер
     * трек (`current`): [RoomOpen.Opened] / [RoomOpen.Failed]. Иначе команда уходит в очередь ожидания (сервис ещё не
     * запущен или мы не на главном) и отвечаем [RoomOpen.Queued]: `RoomPlayback` не считает трек потерянным и не зовёт
     * `open` тут же снова, а пробует на следующем шаге. Повторный `open` того же трека второй play в очередь не добавляет,
     * другого — заменяет прежний ожидающий (`PlaybackCommands.playRoom`), так что старый не сыграет после нового.
     */
    override fun open(track: Track, inRoom: String): RoomOpen {
        val context = RoomContext.of(inRoom)
        if (PlaybackCommands.startNow(listOf(track), 0, context)) {
            return if (state().current?.ref == track.ref) RoomOpen.Opened else RoomOpen.Failed
        }
        ensureService()
        PlaybackCommands.playRoom(track, context)
        return RoomOpen.Queued
    }

    override suspend fun prepareBlend(room: Room, track: Track, stale: () -> Boolean): RoomOverlap? =
        PlaybackCommands.handoffService()?.prepareRoomBlend(room, track, stale)

    override fun syncRate(rate: Double?) = PlaybackCommands.controlRoom(state().context) { it.setRoomRate(rate?.toFloat()) }

    override fun seek(toMs: Long) = PlaybackCommands.controlRoom(state().context) { it.seek(toMs) }

    override fun resume() = PlaybackCommands.controlRoom(state().context) { it.resume() }

    override fun pauseForRoom() = PlaybackCommands.controlRoom(state().context) { it.pauseForRoom() }

    override val pausedOutsideRoom: Boolean get() = state().pausedOutsideRoom

    override fun releaseRoomHold() = PlaybackCommands.controlRoom(state().context) { it.releaseRoomHold() }

    override val lastFailedRef: String? get() = state().failedRef

    override fun stopRoom(inRoom: String, leaving: Boolean) =
        PlaybackCommands.stopRoom(RoomContext.of(inRoom), leaving)
}
