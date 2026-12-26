package com.folzy.sonar.core.offline

import com.folzy.sonar.Action
import com.folzy.sonar.Actions

import android.content.SharedPreferences
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

// Порт `ios/Sonar/Core/Offline/OfflineMode.swift` — офлайн-режим (`general.offline`, `docs/OFFLINE.md` §4, §9): ни байта в
// сеть, видно и играет только то, что лежит на телефоне файлом. **Менять в обоих местах: iOS и Android.**
// Не синхронизируется (`SyncPolicy.localSettings`). Единственный владелец флага — этот класс: он пишет и `OfflineFlag`
// (его читает сторож сети `OfflineGuard`), и сохранённую настройку. Флаг читается из настроек до первых сетевых запросов
// (`OfflineMode.restore`, самая первая строка `SonarApp.onCreate`) — §4.1.
// Отличия от iOS: что делать при смене режима (синк, DM, плеер) подключает приложение (`onChanged`, `queuePrune`) — так
// ядро не знает о плеере; плашка «Сеть пропала» — только логика (`suggesting`), экран — A7 шаг 3.

/** Где лежит сохранённый флаг (`general.offline`). */
interface OfflineFlagStore {
    /** Нечитаемое хранилище → включён: лучше не пустить в сеть, чем пустить в роуминге. */
    fun read(): Boolean

    fun write(isOn: Boolean)
}

/** Флаг в `SharedPreferences` "settings" под ключом `general.offline` — рядом с остальными настройками. */
class PrefsOfflineFlagStore(private val prefs: SharedPreferences) : OfflineFlagStore {
    override fun read(): Boolean = try {
        prefs.getBoolean(OfflineMode.KEY, false)
    } catch (_: ClassCastException) {
        true
    }

    override fun write(isOn: Boolean) {
        prefs.edit().putBoolean(OfflineMode.KEY, isOn).apply()
    }
}

/**
 * Что играет без сети: скачанное (`downloaded`), плюс сторонние источники — кэш волны (`addSource`, шаг 2). Недоступное
 * экраны прячут, а не серят (`OfflineFilter`).
 */
class OfflineAvailability(
    private val isDownloaded: (String) -> Boolean,
    private val downloaded: () -> List<Track>,
) {
    private class Source(val has: (String) -> Boolean, val tracks: () -> List<Track>)

    private val sources = CopyOnWriteArrayList<Source>()

    /** Ещё один источник файлов — кэш волны: есть ли трек и что лежит. */
    fun addSource(has: (String) -> Boolean, tracks: () -> List<Track>) {
        sources.add(Source(has, tracks))
    }

    /** Трек играет без сети: скачан или лежит в другом источнике. */
    fun isAvailableOffline(ref: String): Boolean = isDownloaded(ref) || sources.any { it.has(ref) }

    /** Всё, что играет без сети: скачанное, затем остальные источники (без повторов). */
    fun availableTracks(): List<Track> = searchPool().distinctBy { it.ref }

    /** Название у скачанного файла и в кэше может отличаться. При поиске выбираем версию после сравнения. */
    internal fun searchPool(): List<Track> = downloaded() + sources.flatMap { it.tracks() }
}

class OfflineMode(
    private val store: OfflineFlagStore,
    private val availability: OfflineAvailability,
    /** `general.offline_suggest`. */
    private val suggestEnabled: () -> Boolean = { true },
    /** Режим поменялся (после того, как флаг уже записан): приложение останавливает / возобновляет синк, загрузки. */
    private val onChanged: (isOn: Boolean) -> Unit = {},
) {
    private val lock = Any()
    private val suggestingFlow = MutableStateFlow(false)
    private val prune = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var suggested = false

    /** Режим включён. Читается из `OfflineFlag` — его же видит сторож сети. */
    val isOn: Boolean get() = OfflineFlag.isOn

    val state: StateFlow<Boolean> get() = OfflineFlag.state

    /** Плашка «Сеть пропала · Включить офлайн-режим» (`general.offline_suggest`). */
    val suggesting: StateFlow<Boolean> = suggestingFlow.asStateFlow()

    /**
     * Сигнал «убрать недоступное из «Далее» и «Было»» (§9): приходит при включении режима. Плеер (шаг 2) слушает его и
     * режет очередь через `OfflineQueue.prune`, текущий недоступный трек затухает и встаёт на паузу.
     */
    val queuePrune: SharedFlow<Unit> = prune.asSharedFlow()

    init {
        OfflineFlag.set(store.read())
    }

    /**
     * Включить / выключить. Включили — оборвать начатое в сети и убрать недоступное из очереди (§9); выключили — ничего
     * не догоняем пачкой: проверки идут по своему расписанию, продолжают только синк и очередь «Скачать» (`onChanged`).
     */
    fun set(on: Boolean) {
        synchronized(lock) {
            if (on == OfflineFlag.isOn) return
            suggestingFlow.value = false
            Actions.note(if (on) Action.OFFLINE else Action.ONLINE)
            OfflineFlag.set(on)
            store.write(on)
        }
        if (on) Http.client.dispatcher.cancelAll() // запросы в полёте — сторож их не видит
        onChanged(on)
        if (on) prune.tryEmit(Unit)
    }

    /** Сеть пропала / вернулась (`NetworkStatus`): одна плашка на одну пропажу, сам режим не включается. */
    fun networkChanged(online: Boolean) {
        synchronized(lock) {
            val next = OfflineSuggest.next(suggested, online, OfflineFlag.isOn, suggestEnabled())
            suggested = next.shown
            if (next.show) suggestingFlow.value = true
            if (online) suggestingFlow.value = false
        }
    }

    fun dismissSuggestion() {
        suggestingFlow.value = false
    }

    /** Трек играет без сети: скачан или лежит в кэше волны. */
    fun isAvailable(ref: String): Boolean = availability.isAvailableOffline(ref)

    /** Всё, что играет без сети: скачанное, затем кэш волны (без повторов). */
    val availableTracks: List<Track> get() = availability.availableTracks()

    internal fun search(
        query: String,
        hasAudio: (String) -> Boolean = availability::isAvailableOffline,
        checkActive: () -> Unit,
    ): List<Track> = OfflineSearch.match(availability.searchPool(), query, limit = 100, hasAudio, checkActive)

    /** Фильтр для экранов: в офлайне — только доступное, иначе — всё. */
    val filter: OfflineFilter get() = if (isOn) OfflineFilter(::isAvailable) else OfflineFilter.all

    companion object {
        /** Ключ настройки (`general.offline`) — и в `SharedPreferences`. */
        const val KEY = "general.offline"

        /**
         * Самое начало запуска (`SonarApp.onCreate`): флаг — до проверки обновлений, новинок и синка (§4.1). Нечитаемые
         * настройки — включён.
         */
        fun restore(store: OfflineFlagStore) {
            OfflineFlag.set(store.read())
        }
    }
}
