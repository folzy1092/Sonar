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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

// Волна Sonar Mix в плеере — порт кусков iOS `PlaybackEngine`: `startWave`, `topUpWave`, `rebuildWave`, `finishPlay` (исход
// трека — волне), менять в обоих местах. Подбор — `wave/MyWave.kt`, формулы — `wave/WaveMath.kt`. Всё на главном потоке
// сервиса. Сервис даёт только короткие вызовы: `queueReplaced`, `ended`, `topUpIfNeeded`.

/** Что волне нужно от очереди плеера (реализует `PlaybackService`). */
internal interface WaveHost {
    /** Сколько треков в очереди и позиция текущего (в порядке игры). */
    val size: Int
    val position: Int
    /** Уже звучащий второй дек остаётся, даже если изменилась настройка подбора. */
    val keepNext: Boolean get() = false
    val canRetune: Boolean get() = true

    /** Новая очередь с первого трека: перемешивание выключается, прошлые сбои забываются. */
    fun replace(tracks: List<Track>, context: String?, firstSuggestion: Int)

    /** Дописать порцию в конец; false — не принята (играют итоги), волна вернёт треки в пул. */
    fun append(tracks: List<Track>): Boolean

    /** Оставить в очереди первые [keep] треков, остальные убрать; вернёт убранные. */
    fun truncate(keep: Int): List<Track>

    /** Состояние поменялось — перерисовать (`PlaybackState.error`). */
    fun refresh()
}

/** Что делать со стартом, оборванным `CancellationException`. */
internal enum class StartCancel { Restart, GiveUp, Silent }

/**
 * Подбор бросил отмену. Задача ещё жива ([jobActive]) — это волна отбраковала порцию из-за смены настроек: перезапустить с
 * новыми (не больше [MAX_RESTARTS] раз подряд, без вечного цикла); лимит вышел — сдаёмся с сообщением. Задача отменена —
 * пользователь или новый старт: молча. Сменился аккаунт ([ownerChanged]) — тоже молча: волну прежнего владельца новому
 * не играем.
 */
internal fun cancelOutcome(jobActive: Boolean, restartsLeft: Int, ownerChanged: Boolean = false): StartCancel = when {
    !jobActive || ownerChanged -> StartCancel.Silent
    restartsLeft > 0 -> StartCancel.Restart
    else -> StartCancel.GiveUp
}

private const val MAX_RESTARTS = 3

internal class WaveDriver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: WaveHost,
    private val createWave: () -> MyWave,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Сохранённый режим волны (настройки); в тестах подменяется, чтобы не трогать `SharedPreferences`. */
    private val storedMode: () -> WaveMode = { WaveStore.storedMode(context) },
) {
    private var wave: MyWave? = null
    private var active = false
    private var seed: Track? = null
    private var mode = WaveMode.Own

    /** Режим, в котором подбирается первая порция (пока не подобрана, на экране он). */
    private var pendingMode = WaveMode.Own

    /** Сид идущего старта (null — Sonar Mix): пока грузится, на экране он, смена режима перезапускает старт с ним. */
    private var pendingSeed: Track? = null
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

    /** Идентификатор текущего старта: отменённый старт не трогает индикатор, который уже принадлежит новому. */
    private var startToken = 0

    /**
     * Старт волны: [seed] — «Волна по треку» (null — Sonar Mix), [mode] — режим. Последнее нажатие побеждает: идущий подбор
     * отменяется молча и начинается новый. Сменились настройки волны — подбор перезапускается сам, индикатор не гаснет.
     */
    fun start(seed: Track?, mode: WaveMode, stillCurrent: () -> Boolean = { true }, done: () -> Unit = {}) {
        cancelPendingStart()
        if (OfflineFlag.isOn) {
            say(t("Нет доступа к сети: включён офлайн-режим"))
            done()
            return
        }
        loading = true
        pendingMode = mode
        pendingSeed = seed
        notice = null
        moreJob?.cancel()
        publish()
        // Подбор меняет сессию ещё до сети. Не трогаем действующий Mix, пока старт не победил.
        val candidate = createWave()
        launchStart(seed, mode, startToken, MAX_RESTARTS, candidate.ownerId(), candidate, stillCurrent, done)
    }

    fun cancelPendingStart() {
        startToken += 1
        val job = startJob
        startJob = null
        if (loading) {
            loading = false
            pendingSeed = null
            publish()
        }
        job?.cancel()
    }

    private fun launchStart(
        seed: Track?, mode: WaveMode, token: Int, restartsLeft: Int, owner: String?, candidate: MyWave,
        stillCurrent: () -> Boolean, done: () -> Unit,
    ) {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var restart = false
            try {
                val list = candidate.start(seed, mode)
                if (token != startToken || !coroutineContext.isActive || !stillCurrent()) return@launch
                // пульт включён: список собран здесь, играет ПК (как `forward` в iOS `startWave`)
                if (PlaybackCommands.forwarder?.forward(list, 0) == true) return@launch
                replacing = true
                try {
                    host.replace(list, label(seed), if (seed != null && list.firstOrNull()?.ref == seed.ref) 1 else 0)
                } finally {
                    replacing = false
                }
                wave = candidate
                active = true
                this@WaveDriver.seed = seed
                this@WaveDriver.mode = mode
                retryAtMs = 0L
                if (candidate.takeFreshNote()) notice = t(FRESH_SHORT)
            } catch (cancel: CancellationException) {
                // отбраковка волны (сменились настройки) — задача жива; отмена старта — задача уже отменена
                val current = token == startToken && stillCurrent() && coroutineContext.isActive
                when (cancelOutcome(current, restartsLeft, ownerChanged = candidate.ownerId() != owner)) {
                    StartCancel.Restart -> restart = true
                    // настройки дрожат слишком долго: не молчим, иначе «Подбираю…» просто пропадёт
                    StartCancel.GiveUp -> notice = t("Сейчас режим не включился. Попробуй ещё раз.")
                    StartCancel.Silent -> throw cancel
                }
            } catch (e: Exception) {
                if (token == startToken && stillCurrent() && coroutineContext.isActive) notice = failureText(e)
            } finally {
                if (!restart) {
                    if (token == startToken) {
                        loading = false
                        pendingSeed = null
                        startJob = null
                        publish()
                        host.refresh()
                    }
                    done()
                }
            }
            if (restart) launchStart(seed, mode, token, restartsLeft - 1, owner, candidate, stillCurrent, done)
        }
        startJob = job
        job.start()
    }

    /** Очередь заменена не волной (пользователь запустил своё) — волна закончилась. Вызывает сервис до смены очереди. */
    fun queueReplaced() {
        queueGen += 1
        moreJob?.cancel()
        if (!replacing) cancelPendingStart()
        if (!active) return
        wave = null
        active = false
        seed = null
        notice = null
        publish()
    }

    /** Исход трека волны (`reward` — оценка исхода `PlayHistory.ended`). Серия ранних пропусков — пересборка «Далее». */
    fun ended(track: Track, reward: Double, manualSkip: Boolean, listenedMs: Int) {
        if (!active) return
        val running = wave ?: return
        notice = null
        if (!running.ended(track, reward, manualSkip, listenedMs)) return
        // позицию плеер сменит сразу после этого вызова — пересборка следующим шагом главного потока
        val generation = queueGen
        scope.launch(Dispatchers.Main) { if (generation == queueGen && wave === running) rebuild() }
    }

    /** Волна: до конца очереди меньше трёх — следующая порция (`Autoplay.left` на iPhone). Дёшево: зовётся с тика плеера. */
    fun topUpIfNeeded(force: Boolean = false) {
        if (!active || loading || moreJob?.isActive == true || !force && host.size - host.position - 1 >= LEFT) return
        if (OfflineFlag.isOn || nowMs() < retryAtMs) return
        val gen = queueGen
        val running = wave ?: return
        moreJob = scope.launch {
            val fresh = try {
                running.more()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (!coroutineContext.isActive || gen != queueGen || !active) return@launch
                if (force || e is WaveError) say(failureText(e))
                retryAtMs = nowMs() + RETRY_MS
                return@launch
            }
            if (!coroutineContext.isActive || gen != queueGen || !active) return@launch
            if (fresh.isEmpty()) {
                retryAtMs = nowMs() + RETRY_MS
                if (force) say(t("Sonar Mix пока нечего предложить"))
                return@launch
            }
            if (!host.append(fresh)) {
                // очередь пересобрана, пока шёл запрос, или итоги не приняли порцию — вернуть в пул
                running.unserve(fresh)
                return@launch
            }
            if (running.takeFreshNote()) say(t(FRESH_SHORT))
            else {
                notice = null
                publish()
                host.refresh()
            }
            // до конца всё ещё близко (порция мала) — следующий тик попросит ещё
        }
    }

    /** Смена подбора не запускает звук: работа только с будущими рекомендациями этой сессии. */
    fun retune(newMode: WaveMode = mode, reduce: Track? = null, undo: String? = null) {
        val running = wave ?: return
        if (!active || !host.canRetune || host.size == 0 || OfflineFlag.isOn) return
        if (reduce != null && !running.feedback.reduce(reduce)) return
        if (undo != null && !running.feedback.undo(undo)) return
        if (loading) cancelPendingStart()
        queueGen++
        moreJob?.cancel()
        moreJob = null
        retryAtMs = 0L
        notice = null
        running.unserve(host.truncate(host.position + if (host.keepNext) 2 else 1))
        mode = newMode
        running.retune(mode)
        publish()
        host.refresh()
        topUpIfNeeded(force = true)
    }

    /** Сервис остановлен — состояние волны сбросить. */
    fun reset() {
        queueGen += 1
        cancelPendingStart()
        moreJob?.cancel()
        wave = null
        active = false
        loading = false
        seed = null
        pendingSeed = null
        notice = null
        WaveStore.update { WaveState(mode = storedMode()) }
    }

    /** Серия ранних пропусков: убрать ещё не игравшие треки волны, кроме ближайшего, и подобрать заново. */
    private fun rebuild() {
        if (!active || host.size == 0) return
        val gone = host.truncate(minOf(host.size, host.position + KEEP_AFTER_CURRENT))
        if (gone.isEmpty()) return
        queueGen += 1
        wave?.unserve(gone)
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
        val shownSeed = if (loading) pendingSeed else seed
        val feedback = wave?.feedback?.takeIf { active && !loading }
        WaveStore.update {
            WaveState(active = active, mode = shown, seed = shownSeed, loading = loading,
                reasons = feedback?.explanation.orEmpty(), lastReduced = feedback?.last,
                shortage = feedback != null && wave?.shortage == true)
        }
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
