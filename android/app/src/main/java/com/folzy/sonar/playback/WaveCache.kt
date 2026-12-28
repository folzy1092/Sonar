package com.folzy.sonar.playback

import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.downloads.NetworkState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Порт `WaveCache` (`ios/Sonar/Playback/WaveCache.swift`) — **менять в обоих местах: iOS и Android.** Волна без сети
// (`storage.wave_offline`): на безлимитной сети следующие 15 треков волны подкачиваются в свою папку (`filesDir/WaveCache`,
// не `Downloads`: не «Скачанные», сыгранное уходит), без сети плеер играет их оттуда. Качает тот же `DownloadStore`, что и
// «Скачать» (файл; HLS SoundCloud склеивается), по два за раз. Сыгранное и ушедшее из «Далее» удаляется. План — `WaveCachePlan`.
// Отличия от iOS: сеть — `StateFlow<NetworkState>` (`NetworkStatus.state`); состояние под замком, шаги подкачки — на `scope`;
// включённость берётся из настройки в момент вызова (`enabled`) — на Android общего хранилища настроек ещё нет.

class WaveCache(
    private val store: DownloadStore,
    private val network: StateFlow<NetworkState>,
    /** Скачанные вручную (`SonarApp.downloads`): их в кэш не качаем. */
    private val downloadedRefs: () -> Set<String>,
    /** `storage.wave_offline`. */
    private val enabled: () -> Boolean,
    private val scope: CoroutineScope,
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    private val pumpDelayMs: Long = PUMP_DELAY_MS,
) {
    private val lock = Any()

    /** Что ещё скачать, по порядку. */
    private val queue = ArrayDeque<Track>()

    /** Уже пробовали в эту сессию — не повторять (HLS без файла, ошибки). */
    private val attempted = HashSet<String>()
    private var pump: Job? = null
    private var lastUpcoming: List<Track> = emptyList()
    private var lastCurrent: Track? = null
    private var lastEnabled = false
    private var lastNetwork = network.value

    init {
        store.schedule(network.value.limited, null)
        scope.launch {
            network.collect { state ->
                val changed = synchronized(lock) { (state != lastNetwork).also { lastNetwork = state } }
                if (changed) {
                    store.schedule(state.limited, synchronized(lock) { lastUpcoming.firstOrNull()?.ref })
                    reapply()
                }
            }
        }
    }

    val isOnline: Boolean get() = network.value.isOnline

    fun localFile(ref: String): File? = store.localFile(ref)

    fun localCover(url: String): File? = store.localCover(url)

    /** Дождаться индекса на IO до восстановления локальной очереди. */
    internal fun load() = store.load()

    /** Трек в кэше волны (для фильтров офлайна). */
    fun has(ref: String): Boolean = store.isDownloaded(ref)

    /** Что лежит в кэше волны — для офлайн-главной. */
    val tracks: List<Track> get() = store.downloaded.value

    fun quality(ref: String): String? = store.quality(ref)?.let { t("{quality} · офлайн", mapOf("quality" to it)) }

    /** Сколько места занято (для Хранилища). */
    val totalBytes: Long get() = store.totalBytes
    internal val directory: File get() = store.directory
    internal val downloaded get() = store.downloaded
    internal fun audioWaiting(waiting: Boolean) = store.audioWaiting(waiting)

    /** Плеер зовёт при смене трека и очереди: [enabled] читается из настройки. */
    fun refresh(upcoming: List<Track>, current: Track?, isWave: Boolean) =
        update(upcoming, current, isWave, enabled())

    /**
     * Не волна — ничего (кэш ждёт следующей волны); выключено — очистить. В офлайне — ни подкачки, ни чистки: сыгранное
     * ещё пригодится без сети.
     */
    fun update(upcoming: List<Track>, current: Track?, isWave: Boolean, enabled: Boolean) {
        if (!isWave && enabled) return
        if (isOffline()) return
        synchronized(lock) {
            lastUpcoming = upcoming
            lastCurrent = current
            lastEnabled = enabled
            val plan = WaveCachePlan.plan(
                upcoming = upcoming.map { it.ref },
                current = current?.ref,
                cached = store.downloaded.value.mapTo(HashSet()) { it.ref },
                downloaded = downloadedRefs(),
                attempted = attempted,
                enabled = enabled,
            )
            plan.evict.forEach(store::remove)
            val byRef = upcoming.associateBy { it.ref }
            queue.clear()
            plan.fetch.mapNotNullTo(queue) { byRef[it] }
        }
        // оборванное офлайном или уходом с Wi-Fi ждёт в очереди хранилища — подтолкнуть
        store.resume()
        startPump()
    }

    /** Сеть сменилась (пришёл Wi-Fi) — продолжить с тем же «Далее». */
    private fun reapply() {
        val (upcoming, current) = synchronized(lock) {
            if (!lastEnabled) return
            lastUpcoming to lastCurrent
        }
        update(upcoming, current, isWave = true, enabled = true)
    }

    /** Качать по [WaveCachePlan.PARALLEL] за раз и только на безлимитной сети; ушли с Wi-Fi — ждать. */
    private fun startPump() {
        synchronized(lock) {
            if (pump?.isActive == true || queue.isEmpty()) return
            pump = scope.launch {
                while (isActive) {
                    if (!step()) return@launch
                    delay(pumpDelayMs)
                }
            }
        }
    }

    /** Шаг подкачки: false — очередь пуста, подкачка закончилась. */
    internal fun step(): Boolean = synchronized(lock) {
        if (queue.isEmpty()) return false
        if (network.value.isUnmetered && !isOffline()) {
            while (busy() < WaveCachePlan.PARALLEL && queue.isNotEmpty()) {
                val track = queue.removeFirst()
                attempted.add(track.ref)
                store.download(track)
            }
        }
        true
    }

    /** Сколько загрузок кэша ждёт очереди или качается (ошибки не считаем). */
    private fun busy(): Int = store.states.value.values.count { it !is DownloadState.Failed }

    companion object {
        /** Настройка «Волна офлайн» — ключ общий с ПК и iPhone. */
        const val SETTING_KEY = "storage.wave_offline"

        private const val PUMP_DELAY_MS = 2_000L
    }
}
