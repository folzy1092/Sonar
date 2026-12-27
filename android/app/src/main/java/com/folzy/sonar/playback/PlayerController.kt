package com.folzy.sonar.playback

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.root.MiniPlayerState
import com.folzy.sonar.app.root.MiniRoomReturn
import com.folzy.sonar.app.root.miniPlayerState
import com.folzy.sonar.app.root.playbackProgress
import com.folzy.sonar.app.root.projectMiniPlayer
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.core.blend.BlendRatingView
import com.folzy.sonar.playback.blend.BlendUiState
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveStore
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicBoolean
import com.folzy.sonar.core.blend.BlendFixedTempoTarget
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.playable
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.features.player.roomControls
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.SonarWaveInputs
import com.folzy.sonar.playback.wave.SonarWaveSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

// Сторона приложения для `PlaybackService`: держит `MediaController` (он запускает и держит сервис), отдаёт экранам
// состояние плеера и действия. Всё — на главном потоке. Подключаемся при первом `play`, а не на старте: пока ничего не
// играло, сервис (ExoPlayer, сессия) не нужен.

private const val PREFS = "sonar_player"
private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"

/**
 * Спрашивать ли разрешение на уведомления: только API 33+, только если ещё не дали и ещё не спрашивали. Один раз:
 * отказ — звук играет без уведомления, второй раз не просим.
 */
internal fun shouldRequestNotifications(sdkInt: Int, granted: Boolean, alreadyAsked: Boolean): Boolean =
    sdkInt >= Build.VERSION_CODES.TIRAMISU && !granted && !alreadyAsked

@Stable
class PlayerController internal constructor(
    private val context: Context,
    private val requestNotifications: () -> Unit,
) {
    /** Состояние плеера (то же, что `PlaybackService.state`). */
    val state: StateFlow<PlaybackState> get() = PlaybackService.state

    /** Ссылки треков в Любимых — для ♥ в мини-плеере. */
    val liked: StateFlow<Set<String>> get() = SonarApp.library.likedRefs

    private var connection: ListenableFuture<MediaController>? = null

    init {
        WaveStore.loadMode(context)
        active = this
    }

    /** Играть [tracks] с [index]; [context] — подпись, откуда очередь («Поиск», название альбома). */
    fun play(tracks: List<Track>, index: Int, context: String?) = playPlaylist(tracks, index, context, QueueOrigins())

    internal fun playPlaylist(tracks: List<Track>, index: Int, context: String?, sources: QueueOrigins) {
        if (index !in tracks.indices) return
        connect()
        askNotificationsOnce()
        PlaybackService.commands.play(tracks, index, context, sources)
    }

    internal suspend fun playShared(track: Track, audio: SharedAudio, intent: Long): Boolean {
        connect()
        askNotificationsOnce()
        return PlaybackService.commands.shared(track, audio, intent)
    }

    internal fun beginTempoPreparation(cancel: () -> Unit) = PlaybackCommands.beginTempoPreparation(cancel)
    internal fun finishTempoPreparation(ticket: PlaybackModeStart.Ticket) = PlaybackCommands.finishModeStart(ticket)

    internal fun fixedTempoSnapshot(seed: Track): FixedTempoSnapshot = FixedTempoSnapshot.of(
        state.value, PlaybackService.accountKey(), PlaybackCommands.forwarder?.isActive == true,
        PlaybackCommands.tempoSeedRate(seed.ref), PlaybackCommands.tempoQueueRevision(),
    )

    /**
     * Снимок делается на главном потоке по нажатию, до запуска корутины. Новая очередь не затирается старым подбором.
     * Итог всегда с текстом, кроме отмены корутины (человек нажал «Отменить подбор по темпу» или запустил новый подбор).
     */
    internal suspend fun prepareFixedTempo(
        seed: Track, ticket: PlaybackModeStart.Ticket, initial: FixedTempoSnapshot, current: () -> Boolean = { true },
    ): FixedTempoResult {
        val task = currentCoroutineContext()
        val rate = initial.rate
        val hub = SonarApp.blend
        fun verdict() = FixedTempoGuard.check(
            initial, fixedTempoSnapshot(seed), task.isActive && PlaybackCommands.ownsModeStart(ticket) && current(), OfflineFlag.isOn,
        )
        fun valid() = verdict() == FixedTempoVerdict.Ok
        fun stopped(): FixedTempoResult = FixedTempoResult(FixedTempoGuard.message(verdict())?.let { t(it) })
        fun failed(key: String) = FixedTempoResult(t(key))
        if (OfflineFlag.isOn) return failed("Нет сети для подбора по темпу")
        if (initial.currentRef != seed.ref) return failed("Сначала включи этот трек, затем выбери режим темпа.")
        if (!valid()) return stopped()
        if (!hub.canPrepareTempo()) return failed("Подбор по темпу работает только по Wi-Fi")
        return try {
            val analysis = hub.prepareTempo(seed) ?: return if (valid()) failed("Не удалось определить ритм трека") else stopped()
            val target = BlendFixedTempoTarget.of(analysis, rate) ?: return failed("Не удалось определить ритм трека")
            if (!valid()) return stopped()
            val wave = MyWave(SonarWaveSource(), SonarWaveInputs())
            val pool = wave.start(seed, WaveStore.storedMode(context))
                .filter { it.available && it.ref != seed.ref }.distinctBy { it.ref }
            val ready = mutableListOf<Track>()
            var inspected = 0
            for (candidate in pool.take(12)) {
                inspected += 1
                if (!valid()) return stopped()
                if (!hub.canPrepareTempo()) return failed("Подбор по темпу работает только по Wi-Fi")
                if (candidate.ref in SonarApp.library.disliked.value) continue
                val probe = hub.prepareTempo(candidate) ?: continue
                if (target.rate(probe) == null) continue
                ready += candidate
                if (ready.size == 3) break
            }
            if (!valid()) return stopped()
            val next = ready.firstOrNull() ?: return failed("Нет треков, которые подходят по темпу")
            for (track in listOf(seed, next)) {
                if (!valid()) return stopped()
                if (initial.currentRef != track.ref) SonarApp.music.playable(track, pin = SonarApp.library.source(track.ref))
            }
            if (!valid()) return stopped()
            connect()
            askNotificationsOnce()
            val refill = FixedTempoRefill(pool.drop(inspected), wave::more)
            val started = suspendCancellableCoroutine<Boolean> { result ->
                PlaybackCommands.fixedTempo(seed, ready, t("В темпе трека"), ticket, refill, { result.isActive && valid() }) {
                    if (result.isActive) result.resume(it)
                }
            }
            when {
                started && PlaybackCommands.ownsModeStart(ticket) -> FixedTempoResult(
                    t("В темпе трека · {bpm} BPM", mapOf("bpm" to kotlin.math.round(target.bpm).toInt().toString())),
                    started = true,
                )
                valid() -> failed("Сейчас режим не включился. Попробуй ещё раз.")
                else -> stopped()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (valid()) failed("Не удалось запустить подбор по темпу") else stopped()
        }
    }

    fun endFixedTempo() = PlaybackService.commands.endFixedTempo()

    fun toggle() = PlaybackService.commands.toggle()

    internal fun toggleMini(roomReturn: MiniRoomReturn?) {
        if (roomReturn == null) return PlaybackService.commands.toggle(RoomControl.MiniPlayer)
        if (SonarApp.buildPlaybackAllowed()) {
            roomReturn.resume(SonarApp.rooms, state.value.context, PlaybackCommands.roomGeneration)
        }
    }

    internal fun toggleIfCurrent(ref: String, epoch: Long) = PlaybackService.commands.toggleIfCurrent(ref, epoch)

    fun next() = PlaybackService.commands.next()

    fun previous() = PlaybackService.commands.previous()

    fun seek(positionMs: Long) = PlaybackService.commands.seek(positionMs)

    internal fun seekTimeline(
        positionMs: Long, ref: String, queuePosition: Int, context: String?, durationMs: Long, epoch: Long,
    ) = PlaybackService.commands.seekTimeline(positionMs, ref, queuePosition, context, durationMs, epoch)

    internal fun setLyricsLoop(loop: LyricsLoop, enabled: Boolean) =
        PlaybackService.commands.setLyricsLoop(loop, enabled)

    fun setRepeat(mode: RepeatMode) = PlaybackService.commands.setRepeat(mode)

    fun setShuffle(on: Boolean) = PlaybackService.commands.setShuffle(on)

    /** Сведение для экрана: фаза, карточка «Следующий переход», итог (`engine.blend` на iPhone). */
    val blend: StateFlow<BlendUiState> get() = PlaybackService.blendState

    fun blendFinishNow() = PlaybackService.commands.blendFinishNow()

    fun blendAnother() = PlaybackService.commands.blendAnother()

    fun blendPreview() = PlaybackService.commands.blendPreview()

    /** Вопрос «Как прошлый переход?»: о каком переходе и что ответили (`BlendRatings.ask` / `answer` на iPhone). */
    val blendRating: StateFlow<BlendRatingView> get() = SonarApp.blendRatings.view

    fun rateBlend(score: Int) = PlaybackService.commands.blendRate(score)

    /** «Свести в сет» из очереди плеера / «Закончить сет». */
    fun startBlendParty(shown: PlaybackState, name: String) = PlaybackService.commands.blendStartParty(shown, name)

    fun endBlendParty() = PlaybackService.commands.blendEndParty()

    // Волна Sonar Mix (Главная): `waveState` — играет ли и в каком режиме, `waveMode` — сохранённый (`wave.mode`)

    /** Волна сейчас: играет, режим, от какого трека, грузится ли. */
    val waveState: StateFlow<WaveState> get() = WaveStore.state

    /** Сохранённый режим волны (настройка `wave.mode`). */
    val waveMode: WaveMode get() = WaveStore.storedMode(context)

    /** Волна по лайкам в сохранённом режиме; уже играет Sonar Mix — пауза / продолжить (как `playMyWave` на iPhone). */
    fun playMyWave() {
        val wave = waveState.value
        if (wave.active && wave.seed == null && state.value.current != null) {
            toggle()
            return
        }
        startWave(null)
    }

    /** «Волна по треку»: он первым, дальше похожие на него; режим — сохранённый. */
    fun playWave(from: Track) = startWave(from)

    /** Запустить волну: [seed] — «Волна по треку» (null — Sonar Mix), [mode] — режим (по умолчанию сохранённый). */
    fun startWave(seed: Track?, mode: WaveMode = waveMode) {
        connect()
        askNotificationsOnce()
        PlaybackService.commands.startWave(seed, mode)
    }

    /**
     * Сменить режим волны и запомнить; волна играет или ещё грузится — перезапустить в новом режиме (по тому же треку, если
     * была «по треку»; пока грузится, `wave.seed` — сид идущего старта).
     */
    fun setWaveMode(mode: WaveMode) {
        if (mode == waveMode) return
        WaveStore.saveMode(context, mode)
        val wave = waveState.value
        if (wave.loading || wave.active) startWave(wave.seed, mode)
    }

    // Очередь (экран очереди): `state.queue` — в порядке игры, `state.upcoming` — «Далее»

    /** Тап по треку в очереди: позиция в `state.queue`. */
    fun jumpTo(pos: Int) = PlaybackService.commands.jumpTo(pos)

    internal fun jumpToQueueRow(pos: Int, epoch: Long) = PlaybackService.commands.jumpToQueueRow(pos, epoch)

    /** «Следующим». В пустую очередь — начать играть. */
    fun playNext(track: Track) = enqueue { it.playNext(track) }

    /** «В очередь». В пустую очередь — начать играть. */
    fun addToQueue(track: Track) = enqueue { it.addToQueue(track) }

    internal fun enqueueFromPlaylist(track: Track, next: Boolean, origin: PlaylistOrigin) =
        enqueue { it.enqueue(track, next, origin) }

    fun appendTracks(tracks: List<Track>) {
        if (tracks.isNotEmpty()) enqueue { it.appendTracks(tracks) }
    }

    /** Убрать трек «Далее». */
    internal fun editUpcoming(batch: QueueBatch) = PlaybackService.commands.editUpcoming(batch)
    internal fun undoUpcoming(epoch: Long, owner: Long) = PlaybackService.commands.undoUpcoming(epoch, owner)

    internal fun removeUpcoming(row: UpcomingRowTarget) = PlaybackService.commands.removeUpcoming(row)

    /** Трек «Далее» — сразу следующим или в конец очереди. */
    internal fun moveUpcoming(row: UpcomingRowTarget, toEnd: Boolean) = PlaybackService.commands.moveUpcoming(row, toEnd)

    /**
     * «Нет» на оттенке «Вкуса» и «Никогда» артисту: убрать из «Далее» их треки, поставленные волной; играет такой —
     * следующий. [keys] — ключи артистов (`ArtistPrefs.key`), как `PlaybackEngine.dropArtists` на iPhone.
     */
    fun dropArtists(keys: Set<String>) {
        if (keys.isEmpty()) return
        PlaybackService.commands.dropArtists(keys)
    }

    // Музыка итогов (`features/stats/RecapMusicSession.kt`): один трек поверх прежнего, прежнее возвращается по `endRecap`

    /**
     * Запомнить, что играло, и включить [track] итогов с нулевой громкостью (`PlaybackEngine.beginRecap` + `playRecap`).
     * Повторный вызов (следующий трек топа, если первый не открылся) прежнюю очередь не затирает. [title] — подпись очереди.
     */
    fun beginRecap(track: Track, title: String): Boolean {
        connect()
        return PlaybackService.commands.beginRecap(track, title)
    }

    /** Множитель громкости итогов 0…1 (`setRecapGain`); пользовательскую громкость не трогает. */
    fun setRecapGain(gain: Float) = PlaybackService.commands.setRecapGain(gain)

    /** Итоги закрыли: вернуть прежнюю очередь на паузе, с той же секунды; своё включили — не трогать. */
    fun endRecap() = PlaybackService.commands.endRecap()

    // Скорость, тон, эквалайзер (лист скорости и экран эквалайзера): общие для всех треков, хранятся в `SoundPrefs`

    private val soundPrefs: SoundPrefs get() = SoundPrefs.of(context)

    /** Скорость, тон и эквалайзер сейчас. */
    val sound: StateFlow<SoundState> get() = soundPrefs.state

    /**
     * Фактическая скорость текущего медиа-элемента, в том числе в комнате, при сведении и в фиксированном темпе.
     * Пока подходящий дек ещё не готов, null. В настройки [sound] не попадает.
     */
    val heardRate: StateFlow<Double?> get() = PlaybackService.heardRate

    /** Скорость 0.5…2. */
    fun setRate(value: Double) = soundPrefs.setRate(value)

    /** Тон в полутонах ±12; при связи со скоростью двигает скорость. */
    fun setPitch(semitones: Double) = soundPrefs.setPitch(semitones)

    fun setPitchLinked(on: Boolean) = soundPrefs.setPitchLinked(on)

    /** Кривая эквалайзера: 12 чисел ±12 дБ (`EqMath.frequencies`). */
    fun setEqGains(gains: List<Double>) = soundPrefs.setEqGains(gains)

    fun setEqEnabled(on: Boolean) = soundPrefs.setEqEnabled(on)

    /** ♥ текущего трека. */
    fun toggleLike() {
        val track = state.value.current ?: return
        SonarApp.library.toggleLike(track)
    }

    /** Отпустить `MediaController`; сервис сам решает, жить ли дальше (играет — живёт). */
    fun release() {
        connection?.let(MediaController::releaseFuture)
        connection = null
        if (active === this) active = null
    }

    /** Правка очереди: сервис должен быть поднят — в пустой очереди трек начнёт играть. */
    private fun enqueue(command: (PlaybackCommands) -> Unit) {
        connect()
        if (state.value.current == null) askNotificationsOnce()
        command(PlaybackService.commands)
    }

    /**
     * Запуск процесса: есть снимок очереди и режим не «Ничего» — поднять сервис, он восстановит очередь на паузе (до первых
     * команд). Привязка (`MediaController`), а не foreground-сервис: без воспроизведения тот с Android 12 не стартует. Проверка
     * файлов — на фоне; один раз на окно: пересозданное окно отпустило прежнее подключение (`release`), сервис мог умереть — снимок проверяется заново.
     */
    suspend fun restoreAtLaunch() {
        val need = withContext(Dispatchers.IO) {
            RestoreLaunch.needsService(
                PlaybackService.restoreMode(context),
                SonarApp.playbackSnapshots.hasSnapshot(PlaybackService.accountKey()),
            )
        }
        if (!launchChecked.compareAndSet(false, true)) return
        if (need) connect()
    }

    /** Проверка «поднять сервис ради снимка» сделана этим окном: новое окно (поворот, тема, язык) проверяет заново. */
    private val launchChecked = AtomicBoolean(false)

    private fun connect() {
        if (connection != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                // плеер управляется нашими командами, контроллер нужен, чтобы сервис поднялся и жил; не подключился —
                // в лог и забыть подключение: следующий `play` переподключится
                runCatching { future.get() }.onFailure {
                    Log.w(TAG, "MediaController не подключился", it)
                    if (connection === future) connection = null
                }
            },
            ContextCompat.getMainExecutor(context),
        )
        connection = future
    }

    private fun askNotificationsOnce() {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val asked = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        if (!shouldRequestNotifications(Build.VERSION.SDK_INT, granted, asked)) return
        prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
        requestNotifications()
    }

    companion object {
        private const val TAG = "SonarPlayer"

        /** Последний открытый плеер окна: через него комната поднимает сервис (`ServiceRoomPlayer.ensureService`). */
        private var active: PlayerController? = null

        /** Запуск из листов сета и конвертации, где контроллер окна не передаётся напрямую. */
        internal fun playFromSheet(
            tracks: List<Track>, index: Int, context: String,
            connect: () -> Unit = ::ensureService,
            submit: (List<Track>, Int, String) -> Unit = PlaybackCommands::play,
        ) {
            if (index !in tracks.indices) return
            // Первой командой может быть запуск уже найденных треков. Без связи с сервисом очередь останется ждать.
            connect()
            submit(tracks, index, context)
        }

        /** Поднять сервис плеера, если открыто окно (только с главного потока). Окна нет — комната подождёт. */
        fun ensureService() {
            active?.connect()
        }
    }
}

/**
 * Плеер для экранов: одно подключение на окно, отпускается вместе с ним. Ошибку плеера (`state.error`) показывает
 * системным Toast один раз на событие.
 */
@Composable
fun rememberPlayer(): PlayerController {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val controller = remember {
        PlayerController(context.applicationContext) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    DisposableEffect(controller) { onDispose { controller.release() } }
    LaunchedEffect(controller) { controller.restoreAtLaunch() }
    val playback by controller.state.collectAsState()
    val error = playback.error
    // последняя показанная ошибка переживает пересоздание окна (поворот): тот же текст второй раз не показываем;
    // ошибка сброшена (новый `play`) — забываем, чтобы такой же сбой показался снова
    var shownError by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(error) {
        errorToShow(error, shownError)?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        shownError = error
    }
    return controller
}

/** Какую ошибку показать: новую, а не ту, что уже показали ([lastShown]); нет ошибки — ничего. */
internal fun errorToShow(error: String?, lastShown: String?): String? = error?.takeIf { it != lastShown }

/**
 * Мини-плеер из состояния плеера и лайков; `null` — ничего не играет. Позиция воспроизведения (раз в 500 мс) сюда не
 * попадает: прогресс отдаётся лямбдой `progress`, которую читает только полоска мини-плеера, — вызывающий не
 * перерисовывается от тиков.
 */
@Composable
fun PlayerController.collectMiniState(): MiniPlayerState? {
    val progress = remember(this) { state.map(::playbackProgress) }.collectAsState(playbackProgress(state.value))
    val progressOf: () -> Float = remember(progress) { { progress.value } }
    // Контекст и карточка — из одного снимка. При возврате личной очереди не смешиваем её с комнатой.
    val (context, mini) = remember(this, progressOf) {
        combine(state, liked) { playback, refs ->
            playback.context to miniPlayerState(playback, refs, progressOf)
        }.distinctUntilChanged()
    }.collectAsState(state.value.let { it.context to miniPlayerState(it, liked.value, progressOf) }).value
    val controls = roomControls(context) ?: return mini
    val live = SonarApp.rooms
    val tracks = if (mini == null && controls.localPaused) live.tracks.collectAsState().value else emptyMap()
    return projectMiniPlayer(mini, context, controls, tracks, live.session, PlaybackCommands.roomGeneration)
}
