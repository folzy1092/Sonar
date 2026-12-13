package com.folzy.sonar.playback

import android.content.Context
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.WaveError
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// Волна Sonar Mix в плеере — порт кусков iOS `PlaybackEngine`: `startWave`, `topUpWave`, `rebuildWave`, `finishPlay` (исход
// трека — волне), менять в обоих местах. Подбор — `wave/MyWave.kt`, формулы — `wave/WaveMath.kt`. Всё на главном потоке
// сервиса. Сервис даёт только короткие вызовы: `queueReplaced`, `ended`, `topUpIfNeeded`.

/** Что волне нужно от очереди плеера (реализует `PlaybackService`). */
internal interface WaveHost {
    /** Сколько треков в очереди и позиция текущего (в порядке игры). */
    val size: Int
    val position: Int

    /** Новая очередь с первого трека: перемешивание выключается, прошлые сбои забываются. */
    fun replace(tracks: List<Track>, context: String?)

    /** Дописать порцию в конец; false — не принята (играют итоги), волна вернёт треки в пул. */
    fun append(tracks: List<Track>): Boolean

    /** Оставить в очереди первые [keep] треков, остальные убрать; вернёт убранные. */
    fun truncate(keep: Int): List<Track>

    /** Состояние поменялось — перерисовать (`PlaybackState.error`). */
    fun refresh()
}

internal class WaveDriver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: WaveHost,
    private val wave: MyWave,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Сохранённый режим волны (настройки); в тестах подменяется, чтобы не трогать `SharedPreferences`. */
    private val storedMode: () -> WaveMode = { WaveStore.storedMode(context) },
) {
    private var active = false
    private var seed: Track? = null
    private var mode = WaveMode.Own

    /** Режим, в котором подбирается первая порция (пока не подобрана, на экране он). */
    private var pendingMode = WaveMode.Own
    private var loading = false

    /** Очередь меняет сама волна — [queueReplaced] не считает это чужой заменой. */
    private var replacing = false
    private var startJob: Job? = null
    private var moreJob: Job? = null

    /** Новая очередь (или сброс) — порции, подобранные под прежнюю, не нужны (`queueId` на iPhone). */
    private var queueGen = 0

    /** После неудачной догрузки не долбить сеть на каждом тике. */
    private var retryAtMs = 0L

    /** Короткое сообщение волны («Свежего мало…», офлайн, нечего предложить) — плеер кладёт его в `PlaybackState.error`. */
    var notice: String? = null
        private set

    /** Старт волны: [seed] — «Волна по треку» (null — Sonar Mix), [mode] — режим. Уже подбирает первую порцию — игнор. */
    fun start(seed: Track?, mode: WaveMode) {
        if (loading) return
        if (OfflineFlag.isOn) {
            say(t("Нет доступа к сети: включён офлайн-режим"))
            return
        }
        loading = true
        pendingMode = mode
        notice = null
        moreJob?.cancel()
        publish()
        startJob = scope.launch {
            try {
                val list = wave.start(seed, mode)
                // пульт включён: список собран здесь, играет ПК (как `forward` в iOS `startWave`)
                if (PlaybackCommands.forwarder?.forward(list, 0) == true) return@launch
                replacing = true
                try {
                    host.replace(list, label(seed))
                } finally {
                    replacing = false
                }
                active = true
                this@WaveDriver.seed = seed
                this@WaveDriver.mode = mode
                if (wave.takeFreshNote()) notice = t(FRESH_SHORT)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                notice = failureText(e)
            } finally {
                loading = false
                publish()
                host.refresh()
            }
        }
    }

    /** Очередь заменена не волной (пользователь запустил своё) — волна закончилась. Вызывает сервис до смены очереди. */
    fun queueReplaced() {
        queueGen += 1
        moreJob?.cancel()
        if (!replacing) startJob?.cancel()
        if (!active) return
        active = false
        seed = null
        notice = null
        publish()
    }

    /** Исход трека волны (`reward` — оценка исхода `PlayHistory.ended`). Серия ранних пропусков — пересборка «Далее». */
    fun ended(track: Track, reward: Double, manualSkip: Boolean, listenedMs: Int) {
        if (!active) return
        notice = null
        if (!wave.ended(track, reward, manualSkip, listenedMs)) return
        // позицию плеер сменит сразу после этого вызова — пересборка следующим шагом главного потока
        scope.launch(Dispatchers.Main) { rebuild() }
    }

    /** Волна: до конца очереди меньше трёх — следующая порция (`Autoplay.left` на iPhone). Дёшево: зовётся с тика плеера. */
    fun topUpIfNeeded() {
        if (!active || moreJob?.isActive == true || host.size - host.position - 1 >= LEFT) return
        if (OfflineFlag.isOn || nowMs() < retryAtMs) return
        val gen = queueGen
        moreJob = scope.launch {
            val fresh = try {
                wave.more()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                retryAtMs = nowMs() + RETRY_MS
                return@launch
            }
            if (gen != queueGen || !active || !host.append(fresh)) {
                // очередь пересобрана, пока шёл запрос, или итоги не приняли порцию — вернуть в пул
                wave.unserve(fresh)
                return@launch
            }
            if (wave.takeFreshNote()) say(t(FRESH_SHORT))
            // до конца всё ещё близко (порция мала) — следующий тик попросит ещё
        }
    }

    /** Сервис остановлен — состояние волны сбросить. */
    fun reset() {
        queueGen += 1
        startJob?.cancel()
        moreJob?.cancel()
        active = false
        loading = false
        seed = null
        notice = null
        WaveStore.update { it.copy(active = false, loading = false, seed = null, mode = storedMode()) }
    }

    /** Серия ранних пропусков: убрать ещё не игравшие треки волны, кроме ближайшего, и подобрать заново. */
    private fun rebuild() {
        if (!active || host.size == 0) return
        val gone = host.truncate(minOf(host.size, host.position + KEEP_AFTER_CURRENT))
        if (gone.isEmpty()) return
        queueGen += 1
        wave.unserve(gone)
        topUpIfNeeded()
    }

    private fun say(text: String) {
        notice = text
        publish()
        host.refresh()
    }

    private fun publish() {
        val shown = when {
            loading -> pendingMode
            active -> mode
            else -> storedMode()
        }
        WaveStore.update { WaveState(active = active, mode = shown, seed = seed, loading = loading) }
    }

    private fun label(seed: Track?): String =
        if (seed != null) t("Sonar Mix по «{title}»", mapOf("title" to seed.title)) else t("Sonar Mix")

    private fun failureText(e: Exception): String =
        if (e is WaveError) t(e.ru) else ServiceErrorText.text(e)

    private companion object {
        const val LEFT = 3
        const val KEEP_AFTER_CURRENT = 2
        const val RETRY_MS = 15_000L
        const val FRESH_SHORT = "Свежего мало, добавил незнакомое"
    }
}
