package com.folzy.sonar.playback

import kotlinx.coroutines.withTimeoutOrNull
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomGeneration
import com.folzy.sonar.playback.wave.WaveMode

// Что `PlaybackService` отдаёт приложению: состояние (`PlaybackState`) и команды (`PlaybackCommands`).

/**
 * Что видит приложение (`PlaybackService.state`). Очередь — в порядке игры (с учётом перемешивания), `pos` — индекс
 * текущего трека в `queue`. `isLoading` — ссылка на поток ещё разрешается. `error` — почему очередь
 * остановилась или трек пропущен («Не играет «…»: причина»); текст уже на языке интерфейса. Очищается, когда
 * следующий трек заиграл или пользователь сам запустил что-то. `context` — откуда очередь («Любимые», плейлист),
 * как передали в `play`. `isRecap` — играет трек итогов (`RecapSession`): в «сейчас играет» и историю он не идёт.
 * `failedRef` — ref трека, который не открылся и очередь остановилась (ждёт музыка итогов). `pausedOutsideRoom` — в комнате
 * (`context` = `room:<id>`) плеер на паузе не по воле комнаты: кнопка, гарнитура, фокус (`ServiceRoom.pausedOutside`).
 */
data class PlaybackState(
    val current: Track? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val queue: List<Track> = emptyList(),
    val pos: Int = 0,
    val repeat: RepeatMode = RepeatMode.Off,
    val shuffle: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null,
    val context: String? = null,
    val isRecap: Boolean = false,
    val failedRef: String? = null,
    val pausedOutsideRoom: Boolean = false,
    /** Очередь поднята из снимка после аварии, человек ещё ничего не делал: на сервер не шлём (`NowPushTrigger`). */
    val fromSnapshot: Boolean = false,
    val fixedTempoBpm: Double? = null,
    val fixedTempoTitle: String? = null,
    val timelineEpoch: Long = 0,
    val audioQuality: String? = null,
    val audioSignal: AudioSignal? = null,
    val nextTrackPreview: Track? = null,
    val waitingForAudio: Boolean = false,
    val audioSuppressed: Boolean = false,
    /** Identity of the ordered queue, independent of automatic playback advancement. */
    val queueLayoutEpoch: Long = 0,
    /** Владелец воспроизведения с момента построения очереди, без id аккаунта. */
    val accountGeneration: Long = 0,
    /** Источники в порядке строк экрана, обновляются вместе с queueLayoutEpoch. */
    val queueOrigins: QueueOrigins = QueueOrigins(),
    /** B уже принят в переход. Изменять очередь можно только после него. */
    val keepPartyHead: Boolean = false,
    val canUndoQueue: Boolean = false,
    val lyricsTarget: LyricsTarget? = null,
    val lyricsLoop: LyricsLoop? = null,
    /** Позволяет часам текста сразу принять точную перемотку, даже на долю секунды назад. */
    val lyricsSeekRevision: Long = 0,
    /** Только текущий запуск, без записи причины в файл очереди. */
    val restoredAfter: PlaybackExit? = null,
    /** Только процесс. После приватной границы старое прослушивание нельзя сделать публичным задним числом. */
    val visibilityMark: Long? = privateListening.mark(),
) {
    /** Подпись источника очереди для плашки: в комнате — «Комната», а не служебный `room:<id>` (`contextLabel` iPhone). */
    val contextLabel: String? get() = if (RoomContext.isRoom(context)) t("Комната")
        else fixedTempoTitle ?: context?.takeUnless { it.startsWith("tempo:") }

    /** «Далее»: что играет после текущего, в порядке игры (с учётом перемешивания) — экран очереди. */
    val upcoming: List<Track> get() = queue.drop(pos + 1)
}

/**
 * Команды приложения плееру (`PlaybackService.commands`). Можно звать с любого потока: исполняются на главном.
 * Если сервис ещё не запущен, команды ждут его запуска (не больше [MAX_WAITING]).
 */
object PlaybackCommands {
    private const val MAX_WAITING = 8
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Выход на главный поток; тест подменяет на «сразу» (в JVM-тестах `Looper` не настоящий). */
    internal var poster: (() -> Unit) -> Unit = { run -> main.post { run() } }

    /** Мы на главном потоке? Тест подменяет (в JVM-тестах `Looper` не настоящий). */
    internal var onMain: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() }

    /** Команда, ждущая сервис. [roomKey] (комната + ref) — только у play комнаты: он в очереди один (`playRoom`). */
    private class Waiting(
        val roomKey: Pair<String, String>?,
        val owner: Long = accountGeneration,
        val discard: () -> Unit = {},
        val run: (PlaybackService) -> Unit,
    ) {
        val generation = if (roomKey == null) null else roomGeneration
    }

    private val waiting = ArrayDeque<Waiting>()
    private var service: PlaybackService? = null

    internal fun handoffService(): PlaybackService? = service.takeIf { onMain() }

    /** Меню меняет источник на этом телефоне. Сервис не запускаем и команду в пульт не шлём. */
    internal fun sourceChanged(ref: String) {
        if (onMain() && forwarder?.isActive != true) service?.sourceChanged(ref)
    }
    private val accountEpoch = AtomicLong()
    private val personalEpoch = AtomicLong()
    internal val accountGeneration: Long get() = accountEpoch.get()
    internal val roomGeneration: RoomGeneration get() = RoomGeneration(accountGeneration, personalEpoch.get())

    internal fun personalQueueChosen() {
        personalEpoch.incrementAndGet()
    }

    private fun roomMain(action: () -> Unit) {
        if (onMain()) action() else poster(action)
    }

    /**
     * Пульт ПК (`RemoteGraph.init`): включён — play / «Следующим» / «В очередь» / волна уходят на ПК, телефон молчит
     * (как `RemoteControl.forward*` в iOS `PlaybackEngine`, **менять в обоих местах**). `null` — пульта нет (юнит-тесты,
     * приложение ещё не поднялось): всё играет телефон, как раньше.
     */
    @Volatile
    var forwarder: PlaybackForwarder? = null

    /** Играть [tracks] с позиции [index]; [context] — откуда очередь (для подписи). Пульт включён — играет ПК. */
    fun play(tracks: List<Track>, index: Int = 0, context: String? = null, sources: QueueOrigins = QueueOrigins()) {
        // комната играет на этом устройстве со своими часами: пульт её не перехватывает (как `RoomContext.isRoom` в iOS `play`)
        if (index !in tracks.indices || !SonarApp.buildPlaybackAllowed()) return
        if (!RoomContext.isRoom(context) && forwarder?.forward(tracks, index) == true) return
        if (!RoomContext.isRoom(context)) personalQueueChosen()
        postQueueEdit { it.startQueue(tracks, index, context, sources = sources) }
    }

    internal var intentGeneration = 0L
        private set
    internal fun userActed() { intentGeneration++ }

    private val pauseEpoch = AtomicLong()

    /** Приготовление ссылки и отложенный старт Mix не могут отменить явную паузу. */
    internal fun pauseRequested() {
        userActed()
        pauseEpoch.incrementAndGet()
        modeStart.pause()
    }

    /** UI and service operations both run on the main looper. */
    internal fun isSettled(ref: String) = service?.hasProvisional(ref) != true
    internal fun sessionProtected() = forwarder?.isActive == true || service?.sharedSessionProtected == true

    /** Do not keep a stale link alive while the service starts. A cancelled waiter is harmless. */
    internal suspend fun shared(track: Track, audio: SharedAudio, intent: Long): Boolean {
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        try {
            post(discard = { result.complete(false) }) { service ->
                if (!result.isActive) return@post
                if (intent != intentGeneration || !audio.allowed(track.ref, SonarApp.account.user?.id,
                        com.folzy.sonar.core.net.OfflineFlag.isOn, SonarApp.censorYandex()) || sessionProtected()) {
                    result.complete(false)
                } else service.startShared(track, audio, result)
            }
            return withTimeoutOrNull(15_000L) { result.await() } ?: false
        } finally {
            // Posting only against this instance of the deferred cannot cancel a later click.
            if (!result.isCompleted) {
                result.cancel()
                if (onMain()) service?.finishShared(result, false)
                else poster { service?.finishShared(result, false) }
            }
        }
    }

    private val modeStart = PlaybackModeStart()

    // В отличие от intentGeneration ссылок, этот билет относим только к явным запускам Mix/темпа.
    internal fun beginTempoPreparation(cancel: () -> Unit) = modeStart.begin(cancel)
    internal fun beginWave() = modeStart.begin { service?.cancelPendingWave() }
    internal fun ownsModeStart(ticket: PlaybackModeStart.Ticket, startsAudio: Boolean = false) =
        modeStart.owns(ticket, startsAudio)
    internal fun finishModeStart(ticket: PlaybackModeStart.Ticket) {
        if (onMain()) modeStart.finish(ticket) else poster { modeStart.finish(ticket) }
    }

    internal suspend fun fixedTempo(
        start: TempoStart.Ready, origin: PlaylistOrigin?, title: String, ticket: PlaybackModeStart.Ticket,
        stillCurrent: () -> Boolean,
    ): Boolean {
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        try {
            post(discard = { result.complete(false) }) { target ->
                if (!result.isActive) return@post
                val accepted = ownsModeStart(ticket, startsAudio = start.prepared != null) &&
                    stillCurrent() && target.launchFixedTempo(start, origin, title, result)
                // При запуске от другой записи результат подтвердит основной дек.
                if (!accepted || start.prepared == null) result.complete(accepted)
            }
            return withTimeoutOrNull(10_000L) { result.await() } ?: false
        } finally {
            if (!result.isCompleted) {
                result.cancel()
                if (onMain()) service?.finishShared(result, false)
                else poster { service?.finishShared(result, false) }
            }
        }
    }

    fun endFixedTempo() = post { it.endFixedTempo() }

    /**
     * Играть сразу, а не через очередь главного потока: только если мы на нём и сервис поднят; `false` — не вышло, ничего
     * не сделано. Нужно комнате: ей надо знать, взял ли плеер трек, прямо сейчас (`ServiceRoomPlayer.open`).
     * Автосет также вызывается на главном потоке после сверки очереди. Пульт получает обычные команды отдельно.
     */
    internal fun startNow(tracks: List<Track>, index: Int, context: String?): Boolean {
        val target = service ?: return false
        if (!onMain() || !SonarApp.buildPlaybackAllowed() || index !in tracks.indices) return false
        if (!RoomContext.isRoom(context) && (target.inRoom || forwarder?.isActive == true)) return false
        target.startQueue(tracks, index, context)
        return true
    }

    /**
     * Play комнаты (без пульта ПК) для `ServiceRoomPlayer.open`, когда сразу играть нельзя. Сервис поднят — играет сразу.
     * Нет — ждёт его запуска, но один: тот же трек уже ждёт — не дублируем, другой — заменяет прежний (старый не сыграет
     * после нового). Выкинутый переполнением очереди — комната пришлёт снова на следующем шаге.
     */
    internal fun playRoom(track: Track, context: String) {
        if (!SonarApp.buildPlaybackAllowed()) return
        val key = context to track.ref
        val generation = roomGeneration
        roomMain {
            if (!SonarApp.buildPlaybackAllowed() || generation != roomGeneration) return@roomMain
            val target = service
            when {
                target != null -> target.startQueue(listOf(track), 0, context)
                waiting.any { it.roomKey == key && it.generation == generation } -> Unit
                else -> {
                    waiting.removeAll { it.roomKey != null }
                    enqueueWaiting(Waiting(key) {
                        if (generation == roomGeneration) it.startQueue(listOf(track), 0, context)
                    })
                }
            }
        }
    }

    /** Живая позиция ExoPlayer, мс; null — сервис не поднят, мы не на главном потоке или трек ещё открывается. */
    internal fun livePositionMs(): Long? {
        val target = service ?: return null
        return if (onMain()) target.livePositionMs() else null
    }

    /** Подстройка действует только на загруженную комнату. Старые play/seek не должны догнать личную очередь. */
    internal fun controlRoom(expected: String?, action: (PlaybackService) -> Unit) {
        if (!RoomContext.isRoom(expected)) return
        roomMain {
            val current = service ?: return@roomMain
            if (current.context == expected && SonarApp.buildPlaybackAllowed()) action(current)
        }
    }

    internal fun stopRoom(expected: String, leaving: Boolean) = roomMain {
        waiting.removeAll { it.roomKey?.first == expected }
        service?.stopRoom(expected, leaving)
    }

    /** Отложенная кнопка не должна перейти из комнаты в личный плеер или обратно. */
    private fun userCommand(command: RoomCommand, source: RoomControl) {
        val context = PlaybackService.state.value.context
        val generation = roomGeneration
        val session = if (RoomContext.isRoom(context)) SonarApp.rooms.session else null
        post {
            if (session != null) {
                if (it.context != context || generation != roomGeneration || session != SonarApp.rooms.session) return@post
            } else if (it.inRoom) return@post
            it.userCommand(command, source)
        }
    }

    fun toggle(source: RoomControl = RoomControl.Player) = userCommand(RoomCommand.Toggle, source)

    /** Только для текущего сервиса. Проверка кнопки и действие выполняются в одном проходе главного потока. */
    internal fun widgetCommand(select: (PlaybackState) -> RoomCommand?): Boolean {
        if (!onMain() || !SonarApp.buildPlaybackAllowed()) return false
        val target = service ?: return false
        val state = PlaybackService.state.value
        if (state.accountGeneration != accountGeneration) return false
        // «Назад» зависит от порога воспроизведения между двумя обновлениями виджета.
        val command = select(state.copy(positionMs = target.snapshotPositionMs())) ?: return false
        target.userCommand(command, RoomControl.Widget)
        return true
    }

    /** A cover tap only owns the playback instance visible on release; do not queue it for service startup. */
    internal fun toggleIfCurrent(ref: String, epoch: Long) {
        if (!SonarApp.buildPlaybackAllowed()) return
        poster { service?.toggleIfCurrent(ref, epoch) }
    }

    /** Только пауза: играет — остановить, грузится — не начинать играть, стоит — ничего. Блокировка аккаунта, например. */
    fun pause() = post { it.pauseByUser() }

    /** Следующий по нашей очереди (повтор трека «вперёд» не держит). */
    fun next(source: RoomControl = RoomControl.Player) = userCommand(RoomCommand.Next, source)

    /** «Назад»: после 3 с — в начало трека, раньше — на предыдущий. */
    fun previous(source: RoomControl = RoomControl.Player) = userCommand(RoomCommand.Previous, source)

    fun seek(positionMs: Long) = userCommand(RoomCommand.Seek(positionMs), RoomControl.Player)

    /** The track can advance between the UI's release callback and this main-looper command. */
    internal fun seekTimeline(
        positionMs: Long, ref: String, queuePosition: Int, context: String?, durationMs: Long, epoch: Long,
    ) = post {
        it.seekTimeline(positionMs, ref, queuePosition, context, durationMs, epoch)
    }

    internal fun setLyricsLoop(loop: LyricsLoop, enabled: Boolean) {
        poster {
            if (SonarApp.buildPlaybackAllowed() && forwarder?.isActive != true) service?.setLyricsLoop(loop, enabled)
        }
    }

    fun setRepeat(mode: RepeatMode) = post { it.setRepeat(mode) }

    /** Перемешать / вернуть порядок; текущий трек остаётся тем же. */
    fun setShuffle(on: Boolean) = post { it.setShuffle(on) }

    /** Тап по треку в очереди: перейти на позицию [pos] в `PlaybackState.queue` (дальше или уже сыгранную). */
    fun jumpTo(pos: Int) = post { it.jumpTo(pos) }

    /** A list-row tap owns the exact visible occurrence, never a later queue or service. */
    internal fun jumpToQueueRow(pos: Int, epoch: Long) {
        if (!SonarApp.buildPlaybackAllowed()) return
        poster {
            if (SonarApp.buildPlaybackAllowed()) service?.jumpToQueueRow(pos, epoch)
        }
    }

    /** «Следующим»: сразу после текущего. В пустую очередь — начать играть. */
    fun playNext(track: Track) = enqueue(track, next = true)

    /** «В очередь»: в конец. В пустую очередь — начать играть. */
    fun addToQueue(track: Track) = enqueue(track, next = false)

    fun appendTracks(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        if (!SonarApp.buildPlaybackAllowed()) return
        val batch = tracks.toList()
        if (forwarder?.forwardAppend(batch) == true) return
        // Один слот ожидания даже до подключения сервиса: MAX_WAITING меньше размера капсулы.
        postQueueEdit { it.appendTracks(batch) }
    }

    internal fun enqueue(track: Track, next: Boolean, source: PlaylistOrigin? = null) {
        if (!SonarApp.buildPlaybackAllowed()) return
        if (forwarder?.forwardEnqueue(track, next) == true) return
        postQueueEdit { it.enqueue(track, next, source) }
    }

    internal fun planInsertion(shown: PlaybackState, track: Track, placement: QueuePlacement, source: PlaylistOrigin?): Boolean {
        if (!SonarApp.buildPlaybackAllowed() || forwarder?.isActive == true) return false
        val target = handoffService() ?: return false
        manualQueueEdits.incrementAndGet()
        return target.planInsertion(shown, track, placement, source)
    }

    /** Убрать трек «Далее». */
    internal fun editUpcoming(batch: QueueBatch) = postQueueEdit { it.editUpcoming(batch) }
    internal fun pinUpcoming(batch: QueueBatch, on: Boolean, current: Int) = postQueueEdit { it.pinUpcoming(batch, on, current) }
    internal fun undoUpcoming(epoch: Long, owner: Long) = postQueueEdit { it.undoUpcoming(epoch, owner) }

    internal fun removeUpcoming(row: UpcomingRowTarget) = postQueueEdit { it.removeUpcoming(row) }

    /** Трек «Далее» — сразу следующим или в конец очереди. */
    internal fun moveUpcoming(row: UpcomingRowTarget, toEnd: Boolean) = postQueueEdit { it.moveUpcoming(row, toEnd) }

    /**
     * Волна Sonar Mix: [seed] — «Волна по треку» (он первым), null — по лайкам; [mode] — режим. Состояние — `PlaybackService.waveState`.
     * Пульт включён: «Моя волна» (null) запускает ПК сама; «Волна по треку» собирается здесь, а готовый список уходит на ПК
     * (`WaveDriver.start`), как в iOS `startWave`.
     */
    fun startWave(seed: Track?, mode: WaveMode) {
        val paused = pauseEpoch.get()
        val owner = accountGeneration
        val start: () -> Unit = wave@{
            if (paused != pauseEpoch.get() || owner != accountGeneration || !SonarApp.buildPlaybackAllowed()) return@wave
            // Регистрируем выбор сейчас, а не когда очередь команд доберётся до сервиса.
            val ticket = beginWave()
            if (seed == null && forwarder?.forwardWave() == true) {
                finishModeStart(ticket)
                return@wave
            }
            post(discard = { finishModeStart(ticket) }) {
                if (paused == pauseEpoch.get() && ownsModeStart(ticket, startsAudio = true)) it.startWave(seed, mode, ticket)
                else finishModeStart(ticket)
            }
        }
        if (onMain()) start() else poster(start)
    }

    /** «Нет» / «Никогда» артистам (`ArtistPrefs.key`): убрать из «Далее» их треки, поставленные волной; играет такой — дальше. */
    fun dropArtists(keys: Set<String>) = post { it.dropArtists(keys) }

    /**
     * Музыка итогов: запомнить, что играло, и включить [track] с нулевой громкостью (`RecapSession.begin`). `false` — не играем:
     * пульт включён, звук на ПК (как `playRecap` iPhone) — итоги идут без музыки, пробовать другие треки не надо.
     */
    fun beginRecap(track: Track, title: String): Boolean {
        if (forwarder?.isActive == true) return false
        post { it.beginRecap(track, title) }
        return true
    }

    /** Множитель громкости итогов 0…1 (плавный вход и затухание). */
    fun setRecapGain(gain: Float) = post { it.setRecapGain(gain) }

    /** Итоги закрыли: вернуть прежнюю очередь на паузе, громкость — полная. */
    fun endRecap() = post { it.endRecap() }

    /** Таймер сна: [option] — включить (идущий заменяется), null — выключить. Состояние — `SleepStore.state`. */
    fun setSleep(option: SleepOption?) = post { it.setSleep(option) }

    /** 👍 (1) / 👎 (-1) прошлому переходу — один раз на переход (`BlendRatings.rate`). */
    /** This plan is transient: never enqueue for a future service/account. */
    internal fun blendMoment(shown: PlaybackState, plan: com.folzy.sonar.core.blend.BlendNext, preview: Boolean) {
        val owner = accountGeneration
        val target = service
        if (target == null || forwarder?.isActive == true || !SonarApp.buildPlaybackAllowed()) return
        poster {
            if (owner == accountGeneration && service === target && forwarder?.isActive != true &&
                SonarApp.buildPlaybackAllowed()) target.blendMoment(shown, plan, preview)
        }
    }

    fun blendRate(score: Int) = postBlend { SonarApp.blendRatings.rate(score) }

    /** «Свести в сет» принимает только показанную очередь [shown] с тем же владельцем. */
    fun blendStartParty(shown: PlaybackState, name: String) {
        val revision = tempoQueueRevision()
        postBlend { service ->
            val live = PlaybackService.state.value
            if (service.inRoom || forwarder?.isActive == true || revision != tempoQueueRevision() ||
                !QueueRowSelection.acceptsParty(shown, live, accountGeneration)) return@postBlend
            manualQueueEdits.incrementAndGet()
            SonarApp.blendParty.start(live.queue, name)
        }
    }

    /** «Закончить сет»: очередь остаётся как есть, сет больше не подбирает следующих. */
    fun blendEndParty() = postBlend { SonarApp.blendParty.end() }

    /** Только из тика живого сервиса. Откладывать нельзя: до доставки пользователь может выбрать другой трек. */
    internal fun partyNext(track: Track, replacing: String?): Boolean {
        if (!onMain() || forwarder?.isActive == true || !SonarApp.buildPlaybackAllowed()) return false
        return service?.partyNext(track, replacing) == true
    }

    private fun postBlend(action: (PlaybackService) -> Unit) {
        if (forwarder?.isActive == true) return
        post(action = action)
    }

    /** Приложение ушло в фон: снимок очереди — на диск сейчас. Сервис не поднят — ничего (ждать его не нужно). */
    fun flushSnapshot() = poster { service?.flushSnapshot() }

    internal fun setPrivateSession(active: Boolean) {
        if (active == privateListening.active) return
        privateListening.set(active)
        handoffService()?.privacyChanged()
    }

    /** Вход из «без аккаунта». Без сервиса переносим уже записанные ячейки в том же порядке. */
    fun adoptAccount(ifDetached: () -> Unit = {}) {
        val publicGuest = privateListening.mark()
        val boundary = accountEpoch.incrementAndGet()
        privateListening.changeOwner()
        com.folzy.sonar.playback.wave.WaveSources.select(null, ownerChanged = true)
        poster {
            discardOlderThan(boundary)
            if (boundary == accountGeneration) service?.adoptAccount(publicGuest) ?: ifDetached()
        }
    }

    /** Выход из аккаунта. Одна очистка после уже поставленных записей, в том числе без сервиса. */
    fun forgetQueue(ifDetached: () -> Unit = {}) {
        val boundary = accountEpoch.incrementAndGet()
        privateListening.changeOwner()
        com.folzy.sonar.playback.wave.WaveSources.select(null, ownerChanged = true)
        poster {
            discardOlderThan(boundary)
            service?.forgetForSignOut() ?: ifDetached()
        }
    }

    /** Лайки поменялись снаружи (сердце в приложении) — перерисовать ♥ в уведомлении. */
    fun refreshLike() = post { it.refreshLikeButton() }

    private val manualQueueEdits = AtomicLong()
    internal fun tempoQueueRevision(): Long = manualQueueEdits.get()

    private fun postQueueEdit(action: (PlaybackService) -> Unit) {
        if (!SonarApp.buildPlaybackAllowed()) return
        // Регистрируем ручную правку до того, как команда дождётся сервиса; автодогрузка и транспорт идут отдельно.
        manualQueueEdits.incrementAndGet()
        post(action = action)
    }

    // Выход может случиться и до доставки в главный поток, и пока команда ждёт сервиса.
    // Отмену вызываем после удаления, чтобы обратный вызов мог поставить новую команду.
    private fun discardOlderThan(boundary: Long) {
        val stale = waiting.filter { it.owner < boundary }
        waiting.removeAll { it.owner < boundary }
        stale.forEach { it.discard() }
    }

    private fun post(discard: () -> Unit = {}, action: (PlaybackService) -> Unit) {
        val owner = accountGeneration
        if (!SonarApp.buildPlaybackAllowed()) return discard()
        poster {
            if (owner != accountGeneration || !SonarApp.buildPlaybackAllowed()) return@poster discard()
            val target = service
            if (target != null) {
                action(target)
            } else {
                enqueueWaiting(Waiting(null, owner, discard, action))
            }
        }
    }

    // переполнение — выкидываем самую старую: свежая команда важнее
    private fun enqueueWaiting(command: Waiting) {
        val dropped = if (waiting.size >= MAX_WAITING) waiting.removeFirst() else null
        waiting.addLast(command)
        dropped?.discard?.invoke()
    }

    /** Сколько команд ждёт запуска сервиса — только для тестов (сервис в юнит-тесте не поднять). */
    internal val waitingCount: Int get() = waiting.size

    /** Забыть ждущие команды — только для тестов: очередь ожидания общая на процесс и держит не больше [MAX_WAITING]. */
    internal fun clearWaiting() = waiting.clear()

    internal fun attach(target: PlaybackService) {
        service = target
        while (waiting.isNotEmpty()) {
            val item = waiting.removeFirst()
            if (item.owner == accountGeneration && SonarApp.buildPlaybackAllowed()) item.run(target)
            else item.discard()
        }
    }

    internal fun detach(target: PlaybackService) {
        if (service === target) service = null
    }
}
