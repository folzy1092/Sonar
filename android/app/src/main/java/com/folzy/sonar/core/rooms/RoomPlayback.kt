package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.SoundMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

// Что делать плееру под состояние комнаты (docs/ROOMS.md §2) — порт iPhone `ios/Sonar/Core/Rooms/RoomPlayback.swift`
// и ПК `windows/src/lib/rooms/room-playback.ts`, `room-playback.svelte.ts` и `room-context.ts`: чистый план без плеера
// и сети (его гоняют тесты) и «ведение» — раз в секунду и на каждое новое состояние сверяем плеер с якорем и делаем
// то, что скажет план. Звук, эквалайзер и эффекты у каждого свои. Подстройка ±3 % от общей скорости остаётся в движке.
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
     * Контекст из снимка очереди: комнаты там не бывает (комната живёт только пока мы в ней) — срезаем. Зовёт
     * `PlaybackSnapshot.pick` при восстановлении очереди после запуска (как на iPhone и ПК).
     */
    fun restoredContext(context: String): String = if (RoomContext.isRoom(context)) "" else context

    /** В комнате свой темп трека не действует. */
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
    /** Скорость движка с учётом подстройки. */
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
         *   (тогда вместо подстройки — перемотка на позицию лидера с общей скоростью). Будущий
         *   якорь и конец трека остаются как есть.
         */
        fun make(room: Room, local: RoomLocal, serverNow: Long, force: Boolean = false): RoomPlan {
            val ref = currentRef(room) ?: return idle
            val base = idle.copy(rate = room.rate)
            if (local.ref != ref) return base.copy(load = ref)
            // трек у лидера доиграл (а следующего ещё нет или лидер не успел нажать): стоим на конце, трек не перезагружаем
            if (room.playing && local.durationMs > 0 &&
                RoomCore.anchorPosition(room, serverNow) >= local.durationMs - END_EPSILON_MS
            ) {
                return base
            }
            return when (val action = RoomSync.action(room, localPosition = local.positionMs, serverNow = serverNow)) {
                // якорь в будущем: встаём в начало и включаем ровно к старту
                is SyncAction.Wait -> base.copy(
                    seekMs = if (force || abs(local.positionMs - room.anchor.position) > RoomSync.OK_MS || local.playing)
                        room.anchor.position else null,
                    startInMs = action.startIn,
                )
                is SyncAction.Seek -> base.copy(play = room.playing, seekMs = action.position)
                is SyncAction.Nudge -> {
                    val adjusted = (base.rate * action.rate).coerceIn(SoundMath.RATE_MIN, SoundMath.RATE_MAX)
                    if (force || adjusted == base.rate) base.copy(play = true, seekMs = RoomCore.anchorPosition(room, serverNow))
                    else base.copy(play = true, rate = adjusted)
                }
                is SyncAction.None ->
                    if (force) base.copy(play = room.playing, seekMs = RoomCore.anchorPosition(room, serverNow))
                    else base.copy(play = room.playing)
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

/** Поколения сеанса и последнего выбора личной очереди. Смена A → B → A тоже отзывает старое открытие. */
data class RoomGeneration(val account: Long, val personal: Long)

/** Плеер, каким его видит комната. На Android — движок плеера (`ServiceRoomPlayer`), в тестах — подделка. */
interface RoomPlayer {
    val generation: RoomGeneration

    /** Играет трек этой комнаты (контекст `room:<id>`) — его состояние; иначе null (в плеере чужая музыка или пусто). */
    fun local(inRoom: String): RoomLocal?

    /** Плеер ещё открывает трек — пока не трогаем. */
    val isOpening: Boolean

    /**
     * Трек комнаты в плеер, с паузой на старте. На iPhone `open` возвращает `Bool` (плеер синхронный); на Android до запуска
     * сервиса команды стоят в очереди ожидания — отсюда третье состояние [RoomOpen.Queued].
     */
    fun open(track: Track, inRoom: String): RoomOpen

    suspend fun prepareBlend(room: Room, track: Track, stale: () -> Boolean): RoomOverlap? = null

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

    /** Снять текущий трек и ожидающий запуск этой комнаты. Личная очередь возвращается только при выходе. */
    fun stopRoom(inRoom: String, leaving: Boolean)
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
    blendReady: (Room, Boolean) -> Unit = { _, _ -> },
) : RoomFollower {
    private var room: Room? = null
    private var ticker: Job? = null
    private var startTimer: Job? = null
    private var busy = false
    private var again = false
    private var selectionEpoch = 0L
    private var owner: RoomGeneration? = null
    private var localPaused = false
    private val blend = RoomBlendPlayback(scope, player, resolve, serverNow,
        current = { owner == player.generation },
        held = { localPaused || player.pausedOutsideRoom },
        failed = { missing == it || player.lastFailedRef == it },
        ready = blendReady,
    )
    /** Последний применённый план для диагностики. Ссылку на трек не сохраняем. */
    var lastPlan: RoomPlan? = null
        private set

    /** «Синхронизировать» нажата: ближайший шаг перематывает на якорь, даже если расхождение мелкое. */
    private var forceSeek = false

    /** Ref, который не удалось найти: не долбим сервис каждую секунду, пока трек в комнате не сменится. */
    private var missing: String? = null

    /** Отдельно от ревизии состава, голосов и ответов. После ошибки повторяем только по новому пуску. */
    private var playEpoch = 0L
    private var stalled: Pair<String, Long>? = null

    /** Следовать за комнатой; новый снимок — сразу сверка. */
    override fun follow(room: Room) {
        if (this.room != null && this.room?.id != room.id) stop()
        val known = this.room
        if (known == null) owner = player.generation
        this.room = room
        if (room.closed) {
            stop()
            return
        }
        val changed = known != null && !sameEntry(known, room)
        val promoted = changed && blend.promote(room)
        if (changed) blend.stop()
        if (changed || (known?.playing == false && room.playing)) {
            playEpoch++
            if (!localPaused && owner == player.generation) player.releaseRoomHold()
        }
        val empty = RoomPlan.currentRef(room) == null
        if (changed) {
            selectionEpoch++
            clearStart()
            missing = null
            stalled = null
            forceSeek = false
            // Не ждём очередного тика или открытия старого потока. Даже у соседних копий ref может совпадать.
            if (!promoted && RoomPlan.currentRef(known) != null) player.stopRoom(room.id, leaving = false)
        } else if (empty && player.local(room.id)?.ref != null) {
            // После переподключения первый снимок уже может быть пустым, пока сервис открывает прежний поток.
            player.stopRoom(room.id, leaving = false)
        }
        blend.follow(room)
        if (empty) {
            ticker?.cancel()
            ticker = null
            return
        }
        if (!room.playing) {
            clearStart()
            if (owner == player.generation) {
                val local = player.local(room.id)
                if (local != null && (local.playing || known?.playing == true)) player.pauseForRoom()
            }
        }
        if (ticker == null) {
            ticker = scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    run()
                }
            }
        }
        if (!localPaused) scope.launch { run() }
    }

    private fun sameEntry(before: Room, after: Room): Boolean {
        val old = before.queue.getOrNull(before.pos)
        val next = after.queue.getOrNull(after.pos)
        if (old == null || next == null) return old == next
        if (old.ref != next.ref) return false
        return if (old.entryId != null && next.entryId != null) old.entryId == next.entryId
        else before.pos == after.pos // старый снимок без entry_id
    }

    override fun pauseLocally() {
        val current = room ?: return
        localPaused = true
        blend.pause()
        selectionEpoch++
        clearStart()
        forceSeek = false
        lastPlan = RoomPlan.idle
        if (owner == player.generation && player.local(current.id) != null) player.pauseForRoom()
    }

    /** Жёсткая подстройка прямо сейчас: на якорь лидера, не дожидаясь секундного тика (кнопка «Синхронизировать»). */
    override fun resyncNow() {
        if (room == null) return
        val current = player.generation
        if (owner?.account != current.account) return // новая сессия должна сначала заново войти в комнату
        localPaused = false
        if (owner != current) {
            selectionEpoch++
            owner = current
            stalled = null
        }
        playEpoch++
        // Автоматический тик не долбит каталог, но явная просьба повторяет даже неудачный поиск.
        missing = null
        // нажатие — явное желание вернуться в комнату: чужую паузу (наушники, звонок) снимаем, как при новом состоянии комнаты
        player.releaseRoomHold()
        forceSeek = true
        scope.launch { run() }
    }

    /** Вышли из комнаты или её закрыли: плеер останавливаем, если он играл под комнату. */
    override fun stop() {
        val id = room?.id ?: return
        room = null
        blend.stop()
        localPaused = false
        lastPlan = null
        selectionEpoch++
        missing = null
        forceSeek = false
        stalled = null
        ticker?.cancel()
        ticker = null
        clearStart()
        if (owner == player.generation) player.syncRate(null)
        owner = null
        player.stopRoom(id, leaving = true)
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
        // Человек выбрал личную очередь. Ни тик, ни новое состояние комнаты не возвращают ей управление.
        if (localPaused || owner != player.generation) return
        if (RoomPlan.currentRef(room) == null) return
        if (player.isOpening) return
        val local = player.local(room.id)
        // Не прерываем B в последние 300 мс A, пока ведущий ждёт ответ на blend.finish.
        val mix = room.blend?.takeIf { blend.active }
        if (mix != null && room.playing) {
            val target = RoomCore.anchorPosition(room, serverNow())
            if (target >= mix.aEnd || (local != null && !local.playing && local.durationMs > 0 &&
                local.positionMs >= local.durationMs && target >= mix.aEnd - 350)) return
        }
        val plan = RoomPlan.make(
            room,
            local = local?.let { if (mix != null) it.copy(durationMs = 0) else it } ?: RoomLocal(ref = null, positionMs = 0, durationMs = 0, playing = false),
            serverNow = serverNow(),
            force = forceSeek,
        )
        lastPlan = plan.copy(load = null)
        // флаг гасим, когда шаг дошёл до плеера: пока грузим трек или плеер открывает его, просьба ждёт
        if (plan.load == null) forceSeek = false
        // нечего грузить, а в плеере не комната (комната пустая, лидер ждёт): чужую музыку не трогаем
        if (plan.load == null && local == null) return
        plan.load?.let { ref ->
            load(ref, room)
            return
        }
        clearStart()
        player.syncRate(if (mix == null) plan.rate else 1.0)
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
            if (mayResume(local)) player.resume()
        } else if (!plan.play && playing) {
            player.pauseForRoom()
        }
    }

    /** Можно ли включать плеер: не стоит ли на нём чужая пауза и не лежит ли трек, который только что не открылся. */
    private fun mayResume(local: RoomLocal?): Boolean {
        if (player.pausedOutsideRoom) return false
        val ref = local?.ref
        if (ref == null || ref != player.lastFailedRef) {
            stalled = null
            return true
        }
        val known = stalled
        stalled = ref to playEpoch
        return known != null && known.first == ref && known.second != playEpoch
    }

    private suspend fun load(ref: String, room: Room) {
        // трека не достать (не нашли / плеер не взял) — просьба «Синхронизировать» уходит вместе с ним, а не ждёт до следующего трека
        if (ref == missing) {
            forceSeek = false
            return
        }
        val epoch = selectionEpoch
        val track = try {
            resolve(ref)?.takeIf { it.ref == ref }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (selectionEpoch != epoch || localPaused || owner != player.generation) return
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
