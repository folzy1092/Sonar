package com.folzy.sonar.playback

import android.os.Handler
import android.os.Looper
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveMode

// Что `PlaybackService` отдаёт приложению: состояние (`PlaybackState`) и команды (`PlaybackCommands`).

/**
 * Что видит приложение (`PlaybackService.state`). Очередь — в порядке игры (с учётом перемешивания), `pos` — индекс
 * текущего трека в `queue`. `isLoading` — ссылка на поток ещё разрешается. `error` — почему очередь
 * остановилась или трек пропущен («Не играет «…»: причина»); текст уже на языке интерфейса. Очищается, когда
 * следующий трек заиграл или пользователь сам запустил что-то. `context` — откуда очередь («Любимые», плейлист),
 * как передали в `play`. `isRecap` — играет трек итогов (`RecapSession`): в «сейчас играет» и историю он не идёт.
 * `failedRef` — ref трека, который не открылся и очередь остановилась (ждёт музыка итогов).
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
) {
    /** «Далее»: что играет после текущего, в порядке игры (с учётом перемешивания) — экран очереди. */
    val upcoming: List<Track> get() = queue.drop(pos + 1)
}

/**
 * Команды приложения плееру (`PlaybackService.commands`). Можно звать с любого потока: исполняются на главном.
 * Если сервис ещё не запущен, команды ждут его запуска (не больше [MAX_WAITING]).
 */
object PlaybackCommands {
    private const val MAX_WAITING = 8
    private val main = Handler(Looper.getMainLooper())
    private val waiting = ArrayDeque<(PlaybackService) -> Unit>()
    private var service: PlaybackService? = null

    /** Играть [tracks] с позиции [index]; [context] — откуда очередь (для подписи). */
    fun play(tracks: List<Track>, index: Int = 0, context: String? = null) = post { it.startQueue(tracks, index, context) }

    /** Пауза / продолжить. */
    fun toggle() = post { it.toggle() }

    /** Только пауза: играет — остановить, грузится — не начинать играть, стоит — ничего. Блокировка аккаунта, например. */
    fun pause() = post { it.pause() }

    /** Следующий по нашей очереди (повтор трека «вперёд» не держит). */
    fun next() = post { it.next() }

    /** «Назад»: после 3 с — в начало трека, раньше — на предыдущий. */
    fun previous() = post { it.previous() }

    fun seek(positionMs: Long) = post { it.seek(positionMs) }

    fun setRepeat(mode: RepeatMode) = post { it.setRepeat(mode) }

    /** Перемешать / вернуть порядок; текущий трек остаётся тем же. */
    fun setShuffle(on: Boolean) = post { it.setShuffle(on) }

    /** Тап по треку в очереди: перейти на позицию [pos] в `PlaybackState.queue` (дальше или уже сыгранную). */
    fun jumpTo(pos: Int) = post { it.jumpTo(pos) }

    /** «Следующим»: сразу после текущего. В пустую очередь — начать играть. */
    fun playNext(track: Track) = post { it.enqueue(track, next = true) }

    /** «В очередь»: в конец. В пустую очередь — начать играть. */
    fun addToQueue(track: Track) = post { it.enqueue(track, next = false) }

    /** Убрать трек «Далее» (`offset` 0 — ближайший, как в `PlaybackState.upcoming`). */
    fun removeUpcoming(offset: Int) = post { it.removeUpcoming(offset) }

    /** Трек «Далее» с таким `offset` — сразу следующим или в конец очереди. */
    fun moveUpcoming(offset: Int, toEnd: Boolean) = post { it.moveUpcoming(offset, toEnd) }

    /** Волна Sonar Mix: [seed] — «Волна по треку» (он первым), null — по лайкам; [mode] — режим. Состояние — `PlaybackService.waveState`. */
    fun startWave(seed: Track?, mode: WaveMode) = post { it.startWave(seed, mode) }

    /** «Нет» / «Никогда» артистам (`ArtistPrefs.key`): убрать из «Далее» их треки, поставленные волной; играет такой — дальше. */
    fun dropArtists(keys: Set<String>) = post { it.dropArtists(keys) }

    /** Музыка итогов: запомнить, что играло, и включить [track] с нулевой громкостью (`RecapSession.begin`). */
    fun beginRecap(track: Track, title: String) = post { it.beginRecap(track, title) }

    /** Множитель громкости итогов 0…1 (плавный вход и затухание). */
    fun setRecapGain(gain: Float) = post { it.setRecapGain(gain) }

    /** Итоги закрыли: вернуть прежнюю очередь на паузе, громкость — полная. */
    fun endRecap() = post { it.endRecap() }

    /** Таймер сна: [option] — включить (идущий заменяется), null — выключить. Состояние — `SleepStore.state`. */
    fun setSleep(option: SleepOption?) = post { it.setSleep(option) }

    /** Лайки поменялись снаружи (сердце в приложении) — перерисовать ♥ в уведомлении. */
    fun refreshLike() = post { it.refreshLikeButton() }

    private fun post(action: (PlaybackService) -> Unit) {
        main.post {
            val target = service
            if (target != null) {
                action(target)
            } else {
                // переполнение — выкидываем самую старую: свежая команда важнее
                if (waiting.size >= MAX_WAITING) waiting.removeFirst()
                waiting.addLast(action)
            }
        }
    }

    internal fun attach(target: PlaybackService) {
        service = target
        while (waiting.isNotEmpty()) waiting.removeFirst()(target)
    }

    internal fun detach(target: PlaybackService) {
        if (service === target) service = null
    }
}
