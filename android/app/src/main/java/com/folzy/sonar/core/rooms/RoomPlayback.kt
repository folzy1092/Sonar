package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Что делать плееру под состояние комнаты (docs/ROOMS.md §2) — порт iPhone `ios/Sonar/Core/Rooms/RoomPlayback.swift`
// и ПК `windows/src/lib/rooms/room-playback.ts`, `room-playback.svelte.ts` и `room-context.ts`: чистый план без плеера
// и сети (его гоняют тесты) и «ведение» — раз в секунду и на каждое новое состояние сверяем плеер с якорем и делаем
// то, что скажет план. Менять во всех трёх местах. Звук, эквалайзер и эффекты у каждого свои; скорость в комнате —
// 1× (или ±3 % на подстройку). Время — миллисекунды, `Long`.
// Сторона плеера (реализация `RoomPlayer` на движке Android) — отдельно, не здесь.

/**
 * Контекст плеера в комнате: `room:<id>`. По нему плеер не дописывает «похожие» к очереди из одного трека, не включает
 * Волну и повтор, а слушатель понимает, что играет под комнату.
 */
object RoomContext {
    const val PREFIX = "room:"

    fun of(roomId: String): String = PREFIX + roomId

    fun isRoom(context: String?): Boolean = context?.startsWith(PREFIX) == true
}

/** Решения плеера в комнате — чистые функции (движок тяжёлый для теста, правило проверяем отдельно). */
object RoomRules {
    /** Повтор в комнате не работает: очередь ведёт сервер. */
    fun loop(mode: RepeatMode, inRoom: Boolean): RepeatMode = if (inRoom) RepeatMode.Off else mode

    /**
     * Контекст из снимка очереди: комнаты там не бывает (комната живёт только пока мы в ней) — срезаем. На Android не
     * вызывается: очередь после запуска не восстанавливается, оставлено для паритета с iPhone и ПК.
     */
    fun restoredContext(context: String): String = if (RoomContext.isRoom(context)) "" else context

    /** Скорость, с которой играет плеер: в комнате всегда комнатная (1× или подстройка), своя не действует. */
    fun rate(own: Float, inRoom: Boolean, roomRate: Float?): Float = if (inRoom) (roomRate ?: 1f) else own

    /**
     * Скорость, которую пишем в звук трека: в комнате `current` — комнатная, пишем сохранённую скорость трека (или 1×).
     * На Android не вызывается: сохранённого звука трека здесь нет, оставлено для паритета с iPhone и ПК.
     */
    fun soundRate(current: Float, inRoom: Boolean, saved: Double?): Double =
        if (inRoom) (saved ?: 1.0) else current.toDouble()
}

/** Что сейчас у нас в плеере. */
data class RoomLocal(
    val ref: String?,
    val positionMs: Long,
    /** Длительность трека в плеере; 0 — ещё не знаем. */
    val durationMs: Long,
    val playing: Boolean,
)

data class RoomPlan(
    /** Нужного трека в плеере нет — загрузить его (потом план строится заново). */
    val load: String? = null,
    /** Должен ли звук идти прямо сейчас. */
    val play: Boolean = false,
    /** Куда перемотать; null — не трогать. */
    val seekMs: Long? = null,
    /** Скорость: в комнате 1×, подстройка — 1 ± 3 %. */
    val rate: Double = 1.0,
    /** Трек ещё не стартовал: через сколько мс включить; null — не ждём. */
    val startInMs: Long? = null,
) {
    companion object {
        /** Запас у конца трека: позиция ближе этого к реальной длине — трек у лидера кончился, хвост не крутим. */
        const val END_EPSILON_MS = 300L

        val idle = RoomPlan()

        /** Играющий трек комнаты (`queue[pos]`); закрытая или пустая комната — null. */
        fun currentRef(room: Room): String? {
            if (room.closed || room.pos !in room.queue.indices) return null
            return room.queue[room.pos].ref
        }

        /**
         * @param force «Синхронизировать»: слушатель просит встать на якорь прямо сейчас — даже если расхождение мелкое
         *   (тогда подстройка скоростью и «всё хорошо» заменяются перемоткой на позицию лидера, скорость 1×). Будущий
         *   якорь и конец трека остаются как есть.
         */
        fun make(room: Room, local: RoomLocal, serverNow: Long, force: Boolean = false): RoomPlan {
            val ref = currentRef(room) ?: return idle
            if (local.ref != ref) return idle.copy(load = ref)
            // трек у лидера доиграл (а следующего ещё нет или лидер не успел нажать): стоим на конце, трек не перезагружаем
            if (room.playing && local.durationMs > 0 &&
                RoomCore.anchorPosition(room, serverNow) >= local.durationMs - END_EPSILON_MS
            ) {
                return idle
            }
            return when (val action = RoomSync.action(room, localPosition = local.positionMs, serverNow = serverNow)) {
                // якорь в будущем: встаём в начало и включаем ровно к старту
                is SyncAction.Wait -> idle.copy(
                    seekMs = if (local.positionMs > RoomSync.OK_MS || local.playing) 0L else null,
                    startInMs = action.startIn,
                )
                is SyncAction.Seek -> idle.copy(play = room.playing, seekMs = action.position)
                is SyncAction.Nudge ->
                    if (force) idle.copy(play = true, seekMs = RoomCore.anchorPosition(room, serverNow))
                    else idle.copy(play = true, rate = action.rate)
                is SyncAction.None ->
                    if (force) idle.copy(play = room.playing, seekMs = RoomCore.anchorPosition(room, serverNow))
                    else idle.copy(play = room.playing)
            }
        }
    }
}

/** Чем кончилась попытка открыть трек комнаты в плеере ([RoomPlayer.open]). */
enum class RoomOpen {
    /** Плеер взял трек. */
    Opened,

    /** Команда ждёт запуска сервиса: ещё не ясно, откроется ли трек; следующий шаг ведения спросит снова. */
    Queued,

    /** Плеер не смог открыть трек (файл пропал, офлайн). */
    Failed,
}

/** Плеер, каким его видит комната. На Android — движок плеера (`ServiceRoomPlayer`), в тестах — подделка. */
interface RoomPlayer {
    /** Играет трек этой комнаты (контекст `room:<id>`) — его состояние; иначе null (в плеере чужая музыка или пусто). */
    fun local(inRoom: String): RoomLocal?

    /** Плеер ещё открывает трек — пока не трогаем. */
    val isOpening: Boolean

    /**
     * Трек комнаты в плеер, с паузой на старте. На iPhone `open` возвращает `Bool` (плеер синхронный); на Android до запуска
     * сервиса команды стоят в очереди ожидания — отсюда третье состояние [RoomOpen.Queued].
     */
    fun open(track: Track, inRoom: String): RoomOpen

    fun syncRate(rate: Double?)

    fun seek(toMs: Long)

    fun resume()

    /** Пауза по воле комнаты (лидер остановил, трек ещё не стартовал). */
    fun pauseForRoom()

    /** Плеер на паузе не от комнаты (наушники, таймер сна, звонок, сам человек): не возобновляем, пока она не снята. */
    val pausedOutsideRoom: Boolean

    /** Новое состояние комнаты — снова ведёт она. */
    fun releaseRoomHold()

    /** Трек, который плеер последним не смог открыть. */
    val lastFailedRef: String?

    /** Комната кончилась для плеера: если играл её трек — пауза и контекст сброшен. */
    fun endRoom()
}

/**
 * «Ведение»: следит за комнатой и подгоняет под неё плеер. Всё состояние трогаем с одного потока — [scope] должен
 * работать на главном диспетчере (как `@MainActor` на iPhone), иначе `busy` / `again` не защищают от гонки.
 * Карточка трека по ref ([resolve]: кэш, потом сервис); нет — null, трек у нас пропускается.
 */
class RoomPlayback(
    private val player: RoomPlayer,
    private val resolve: suspend (String) -> Track?,
    private val serverNow: () -> Long,
    private val scope: CoroutineScope,
) : RoomFollower {
    private var room: Room? = null
    private var ticker: Job? = null
    private var startTimer: Job? = null
    private var busy = false
    private var again = false

    /** «Синхронизировать» нажата: ближайший шаг перематывает на якорь, даже если расхождение мелкое. */
    private var forceSeek = false

    /** Ref, который не удалось найти: не долбим сервис каждую секунду, пока трек в комнате не сменится. */
    private var missing: String? = null

    /** Трек в плеере не открылся (404): повторяем только когда комната дала новое состояние (rev), а не каждую секунду. */
    private var stalled: Pair<String, Int>? = null

    /** Следовать за комнатой; новый снимок — сразу сверка. */
    override fun follow(room: Room) {
        val known = this.room
        if (known != null && known.rev != room.rev) player.releaseRoomHold()
        this.room = room
        if (room.closed) {
            stop()
            return
        }
        if (ticker == null) {
            ticker = scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    run()
                }
            }
        }
        scope.launch { run() }
    }

    /** Жёсткая подстройка прямо сейчас: на якорь лидера, не дожидаясь секундного тика (кнопка «Синхронизировать»). */
    override fun resyncNow() {
        if (room == null) return
        // нажатие — явное желание вернуться в комнату: чужую паузу (наушники, звонок) снимаем, как при новом состоянии комнаты
        player.releaseRoomHold()
        forceSeek = true
        scope.launch { run() }
    }

    /** Вышли из комнаты или её закрыли: плеер останавливаем, если он играл под комнату. */
    override fun stop() {
        room = null
        forceSeek = false
        stalled = null
        ticker?.cancel()
        ticker = null
        clearStart()
        player.syncRate(null)
        player.endRoom()
    }

    private fun clearStart() {
        startTimer?.cancel()
        startTimer = null
    }

    suspend fun run() {
        if (busy) {
            again = true
            return
        }
        busy = true
        try {
            do {
                again = false
                step()
            } while (again)
        } finally {
            busy = false
        }
    }

    private suspend fun step() {
        val room = room ?: return
        if (player.isOpening) return
        val local = player.local(room.id)
        val plan = RoomPlan.make(
            room,
            local = local ?: RoomLocal(ref = null, positionMs = 0, durationMs = 0, playing = false),
            serverNow = serverNow(),
            force = forceSeek,
        )
        // флаг гасим, когда шаг дошёл до плеера: пока грузим трек или плеер открывает его, просьба ждёт
        if (plan.load == null) forceSeek = false
        // нечего грузить, а в плеере не комната (комната пустая, лидер ждёт): чужую музыку не трогаем
        if (plan.load == null && local == null) return
        plan.load?.let { ref ->
            load(ref, room)
            return
        }
        clearStart()
        player.syncRate(plan.rate)
        plan.seekMs?.let { player.seek(it) }
        plan.startInMs?.let { startIn ->
            player.pauseForRoom()
            startTimer = scope.launch {
                delay(startIn)
                run()
            }
            return
        }
        val playing = local?.playing ?: false
        if (plan.play && !playing) {
            if (mayResume(local, room)) player.resume()
        } else if (!plan.play && playing) {
            player.pauseForRoom()
        }
    }

    /** Можно ли включать плеер: не стоит ли на нём чужая пауза и не лежит ли трек, который только что не открылся. */
    private fun mayResume(local: RoomLocal?, room: Room): Boolean {
        if (player.pausedOutsideRoom) return false
        val ref = local?.ref
        if (ref == null || ref != player.lastFailedRef) {
            stalled = null
            return true
        }
        val known = stalled
        stalled = ref to room.rev
        // первый провал уже показан тостом; повтор — только на новом состоянии комнаты
        return known != null && known.first == ref && known.second != room.rev
    }

    private suspend fun load(ref: String, room: Room) {
        // трека не достать (не нашли / плеер не взял) — просьба «Синхронизировать» уходит вместе с ним, а не ждёт до следующего трека
        if (ref == missing) {
            forceSeek = false
            return
        }
        val track = resolve(ref)
        if (this.room?.id != room.id) return // пока искали, комната сменилась
        if (track == null) {
            missing = ref
            forceSeek = false
            return
        }
        missing = null
        // плеер мог не взять трек (файл пропал, офлайн) — тогда не крутимся по кругу; команда в очереди — пробуем на следующем шаге
        when (player.open(track, room.id)) {
            RoomOpen.Opened -> again = true
            RoomOpen.Queued -> Unit
            RoomOpen.Failed -> {
                missing = ref
                forceSeek = false
            }
        }
    }

    companion object {
        const val TICK_MS = 1000L
    }
}
