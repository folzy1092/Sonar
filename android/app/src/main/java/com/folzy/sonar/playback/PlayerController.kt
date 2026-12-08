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
import com.folzy.sonar.app.root.miniPlayerState
import com.folzy.sonar.app.root.playbackProgress
import com.folzy.sonar.core.model.Track
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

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

    /** Играть [tracks] с [index]; [context] — подпись, откуда очередь («Поиск», название альбома). */
    fun play(tracks: List<Track>, index: Int, context: String?) {
        if (index !in tracks.indices) return
        connect()
        askNotificationsOnce()
        PlaybackService.commands.play(tracks, index, context)
    }

    fun toggle() = PlaybackService.commands.toggle()

    fun next() = PlaybackService.commands.next()

    fun previous() = PlaybackService.commands.previous()

    fun seek(positionMs: Long) = PlaybackService.commands.seek(positionMs)

    fun setRepeat(mode: RepeatMode) = PlaybackService.commands.setRepeat(mode)

    fun setShuffle(on: Boolean) = PlaybackService.commands.setShuffle(on)

    // Очередь (экран очереди): `state.queue` — в порядке игры, `state.upcoming` — «Далее»

    /** Тап по треку в очереди: позиция в `state.queue`. */
    fun jumpTo(pos: Int) = PlaybackService.commands.jumpTo(pos)

    /** «Следующим». В пустую очередь — начать играть. */
    fun playNext(track: Track) = enqueue { it.playNext(track) }

    /** «В очередь». В пустую очередь — начать играть. */
    fun addToQueue(track: Track) = enqueue { it.addToQueue(track) }

    /** Убрать трек «Далее» (`offset` 0 — ближайший). */
    fun removeUpcoming(offset: Int) = PlaybackService.commands.removeUpcoming(offset)

    /** Трек «Далее» — сразу следующим или в конец очереди. */
    fun moveUpcoming(offset: Int, toEnd: Boolean) = PlaybackService.commands.moveUpcoming(offset, toEnd)

    // Скорость, тон, эквалайзер (лист скорости и экран эквалайзера): общие для всех треков, хранятся в `SoundPrefs`

    private val soundPrefs: SoundPrefs get() = SoundPrefs.of(context)

    /** Скорость, тон и эквалайзер сейчас. */
    val sound: StateFlow<SoundState> get() = soundPrefs.state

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
    }

    /** Правка очереди: сервис должен быть поднят — в пустой очереди трек начнёт играть. */
    private fun enqueue(command: (PlaybackCommands) -> Unit) {
        connect()
        if (state.value.current == null) askNotificationsOnce()
        command(PlaybackService.commands)
    }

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

    private companion object {
        const val TAG = "SonarPlayer"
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
    val mini = remember(this, progressOf) {
        combine(state, liked) { playback, refs -> miniPlayerState(playback, refs, progressOf) }.distinctUntilChanged()
    }.collectAsState(miniPlayerState(state.value, liked.value, progressOf))
    return mini.value
}
