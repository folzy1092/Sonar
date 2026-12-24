package com.folzy.sonar.core.telemetry

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.blend.BlendDone
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Суточная сводка Sonar Mix и сведения (RELEASE_1.0 §Д): копит исходы треков Mix и переходы по локальным дням,
// раз в сутки шлёт завершённые дни на сервер. Логика (накопитель, тело, выбор дней) — `DailySummary.kt`.
// Менять в обоих местах: ПК — windows/src/lib/telemetry.svelte.ts, iPhone — ios/Sonar/Core/Telemetry/TelemetryLive.swift.
//
// Правила: настройка `privacy.improve_mix` выключена — ничего не копим и не шлём, накопленное стираем сразу (один раз на
// переход «вкл → выкл»); не вошли в аккаунт Sonar — не копим и не шлём; офлайн-режим — копим, но не шлём. Проверка
// отправки — через полминуты после каждого перехода в «можно слать» (запуск, вход, выход из офлайна, включили настройку) и раз в час.
// Накопитель — JSON-файл в `filesDir/telemetry/daily.json`, только это устройство: в синк не уходит (не настройка).
// Хуки зовут из горячего пути плеера: они ничего не бросают и молча выходят, если копить нельзя.
//
// Изоляция: хуки зовут с главного потока (плеер, волна, оценки), чтение файла, запись и отправка — на [scope] (IO). Состояние
// под одним замком (в нём только память и ссылки), файл — под вторым: ни чтение, ни кодирование, ни запись замок хуков не держат.
// Накопитель — неизменяемое значение (`TelemetryStore`). Пока файл не прочитан (`start()` читает его в фоне), хуки складывают
// изменения в очередь, а после чтения они применяются по порядку — без потерь. Прочитанный накопитель чистится `pruneStore`.
// Про сессию: 401 и бан [com.folzy.sonar.core.account.ApiClient] сам разбирает (стирает сессию и зовёт `onSessionEnded`) —
// здесь такой день просто остаётся, отправка останавливается.

/** Что плеер, волна и оценки знают о сводке: их хуки (в тестах — свой приёмник). */
interface TelemetrySink {
    /** Трек выдан в Sonar Mix; [n] < 0 — выдача отменена. */
    fun mixServed(mode: String, n: Int = 1)

    /** Исход трека Sonar Mix. */
    fun mixEnded(input: DailySummary.TrackInput)

    /** Сведение довело переход (`BlendController.done`). */
    fun blendDone(done: BlendDone)

    /** Сведение не состоялось — обычный кроссфейд. */
    fun blendFallback(stat: TransitionStat)

    /** Оценка 👍/👎 пришла в окне 60 с — дописать в запись перехода. */
    fun blendRated(done: BlendDone, score: Int)
}

class TelemetryLive(
    private val file: File,
    private val scope: CoroutineScope,
    /** `privacy.improve_mix`. */
    private val enabled: () -> Boolean,
    private val signedIn: () -> Boolean,
    private val offline: () -> Boolean,
    private val version: String,
    private val send: suspend (SummaryBody) -> Unit,
    /** Значение настройки при каждой смене (синк тоже её меняет): выключили — стираем. */
    private val enabledChanges: Flow<Boolean> = emptyFlow(),
    /** «Можно слать» (настройка включена, вошли, не офлайн) при каждой смене: на каждом переходе в «да» — первая проверка через ~30 с. */
    private val readyChanges: Flow<Boolean> = emptyFlow(),
    /** Часы, мс с 1970. */
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val log: (String) -> Unit = {},
) : TelemetrySink {
    private val lock = Any()
    private val ioLock = Any()

    /** Накопитель по дням; null — ещё не читали с диска (хуки пока копят в [queued]). */
    private var store: TelemetryStore? = null

    /** Изменения от хуков, пришедшие до чтения файла: применяются по порядку сразу после него. */
    private val queued = ArrayList<(TelemetryStore) -> TelemetryStore>()

    /** Запись перехода, которую потом дополняет оценка 👍/👎. */
    private var pending: Pending? = null
    private var saveJob: Job? = null
    private var loop: Job? = null
    private var watch: Job? = null
    private var ready: Job? = null
    private var firstSend: Job? = null
    private var sending = false
    private var started = false

    /** Настройка была включена при последней проверке (null — ещё не проверяли): стираем только при переходе в «выкл». */
    private var wasEnabled: Boolean? = null

    /** Меняется при каждом стирании: запись, начатая до него, на диск не попадает. */
    private var epoch = 0

    /** День и номер записи в нём появляются, когда изменение применено к накопителю (при очереди — после чтения файла). */
    private class Pending(val done: BlendDone) {
        var day: String? = null
        var index: Int? = null
    }

    /** Накопитель, как он сейчас в памяти (тесты, `null` — копить не начинали). */
    val snapshot: TelemetryStore? get() = synchronized(lock) { store }

    /** Копить можно: настройка включена и вошли в аккаунт Sonar. */
    val collecting: Boolean get() = enabled() && signedIn()

    /**
     * Запуск (`SonarApp`): слежение за настройкой; первая проверка отправки — через ~30 с после каждого перехода в «можно слать»
     * (при запуске, вошли, вышли из офлайна, включили настройку), дальше раз в час.
     */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        watch = scope.launch { enabledChanges.collect { checkEnabled() } }
        checkEnabled()
        scope.launch { loadQuietly() }
        ready = scope.launch {
            readyChanges.collect { go ->
                firstSend?.cancel()
                firstSend = if (go) scope.launch { delay(START_DELAY_MS); flushQuietly() } else null
            }
        }
        loop = scope.launch {
            while (isActive) {
                delay(HOUR_MS)
                flushQuietly()
            }
        }
    }

    private suspend fun flushQuietly() {
        try {
            flush()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            log("сводка для обучения: отправка не вышла (${e.javaClass.simpleName})")
        }
    }

    fun stop() {
        loop?.cancel()
        watch?.cancel()
        ready?.cancel()
        firstSend?.cancel()
    }

    /** Проверка настройки (тесты зовут напрямую): стирает при переходе в «выкл» и при выключенной настройке на старте. */
    fun checkEnabled() {
        val on = enabled()
        val wipeNow = synchronized(lock) {
            val was = wasEnabled
            wasEnabled = on
            !on && was != false
        }
        if (wipeNow) wipe()
    }

    private fun today(): String = DailySummary.dayKey(now(), zone())

    /** Накопитель прочитан (или стёрт): хуки пишут сразу, а не в очередь. */
    val isLoaded: Boolean get() = synchronized(lock) { store != null }

    private fun loadQuietly() {
        try {
            loadNow()
        } catch (e: Exception) {
            log("сводка для обучения: файл не прочитался (${e.javaClass.simpleName})")
        }
    }

    /**
     * Прочитать накопитель с диска (если ещё не читали) и применить очередь хуков. Файл читается и разбирается вне замка:
     * звать не с главного потока (`start()` делает это на [scope]). Стёрли (`wipe`), пока читали, — прочитанное выбрасывается.
     */
    fun loadNow() {
        val generation = synchronized(lock) {
            if (store != null) return
            epoch
        }
        val text = try {
            if (file.isFile) file.readText(Charsets.UTF_8) else null
        } catch (_: IOException) {
            null
        }
        val parsed = DailySummary.parseStore(text)
        // за долгий офлайн файл не растёт: дни старше недели и кривые сервер всё равно не возьмёт
        val disk = try {
            DailySummary.pruneStore(parsed, today())
        } catch (_: Exception) {
            parsed
        }
        val changed = synchronized(lock) {
            if (store != null || epoch != generation) return
            var current: TelemetryStore = disk
            val waiting = queued.size
            for (change in queued) {
                current = try {
                    change(current)
                } catch (_: Exception) {
                    current
                }
            }
            queued.clear()
            store = current
            waiting > 0 || disk.size != parsed.size
        }
        if (changed) save()
    }

    /** Изменить накопитель, если копить можно; иначе молча выйти. Ничего не бросает, день считается внутри. */
    private fun record(what: String, change: (TelemetryStore, String) -> TelemetryStore) {
        try {
            val applied = synchronized(lock) {
                if (!collecting) return
                val day = today()
                val current = store
                if (current == null) {
                    if (queued.size < MAX_QUEUED) queued.add { change(it, day) }
                    false
                } else {
                    store = change(current, day)
                    true
                }
            }
            if (applied) save()
        } catch (e: Exception) {
            log("сводка для обучения: $what не записалось (${e.javaClass.simpleName})")
        }
    }

    // region хуки

    override fun mixServed(mode: String, n: Int) {
        if (n == 0) return
        record("выдача") { s, day -> DailySummary.recordServed(s, day, mode, n) }
    }

    override fun mixEnded(input: DailySummary.TrackInput) {
        record("исход трека") { s, day -> DailySummary.recordTrackEnd(s, day, input).store }
    }

    override fun blendDone(done: BlendDone) {
        val p = Pending(done)
        record("переход") { s, day ->
            val r = DailySummary.recordBlend(s, day, done.stat, fallback = false)
            p.day = day
            p.index = r.entry
            r.store
        }
        synchronized(lock) { pending = p }
    }

    override fun blendFallback(stat: TransitionStat) {
        record("переход") { s, day -> DailySummary.recordBlend(s, day, stat, fallback = true).store }
    }

    override fun blendRated(done: BlendDone, score: Int) {
        val p = synchronized(lock) { pending }?.takeIf { it.done == done } ?: return
        // запись перехода могла ещё стоять в очереди: номер узнаётся, когда её применят, а оценка идёт следом в той же очереди
        record("оценка перехода") { s, _ ->
            val day = p.day
            val index = p.index
            if (day == null || index == null) s else DailySummary.rateBlend(s, day, index, score) ?: s
        }
    }

    // endregion

    // region диск

    /** Стереть всё накопленное (настройку выключили) и в памяти, и на диске. */
    fun wipe() {
        synchronized(lock) {
            epoch += 1
            store = emptyMap()
            queued.clear()
            pending = null
            saveJob?.cancel()
            saveJob = null
        }
        synchronized(ioLock) {
            try {
                file.delete()
            } catch (_: SecurityException) {
                // не стёрлось — следующая запись всё равно перезапишет пустым
            }
        }
    }

    private fun save() {
        synchronized(lock) {
            if (saveJob != null) return
            saveJob = scope.launch {
                delay(SAVE_DELAY_MS)
                saveNow()
            }
        }
    }

    /**
     * Записать накопитель на диск сейчас (отложенная запись — через [SAVE_DELAY_MS]). Под замком — только ссылка на
     * неизменяемый снимок; кодирование и запись — вне его. Не прочитанный с диска накопитель не пишем: затёрли бы файл.
     */
    fun saveNow() {
        val (snapshot, generation) = synchronized(lock) {
            saveJob?.cancel()
            saveJob = null
            val current = store
            if (!collecting || current == null) return
            current to epoch
        }
        val text = DailySummary.encodeStore(snapshot)
        synchronized(ioLock) {
            // стёрли, пока кодировали, — не воскрешаем
            if (synchronized(lock) { epoch } != generation) return
            writeFile(text, file)
        }
    }

    private fun writeFile(text: String, target: File) {
        try {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            // не записалось — накопитель останется в памяти, запишем при следующем изменении
        }
    }

    // endregion

    // region отправка

    /** Отправить завершённые дни ([DailySummary.flush]). Любая ошибка — остановиться и повторить в следующий час. */
    suspend fun flush() {
        val generation = synchronized(lock) {
            if (sending || !collecting || offline()) return
            sending = true
            epoch
        }
        try {
            // файл ещё не читали (отправка раньше `start()`) — читаем здесь, вне замка и не на вызывающем потоке
            if (!isLoaded) withContext(Dispatchers.IO) { loadNow() }
            val before = synchronized(lock) { store } ?: return
            val result = DailySummary.flush(before, today(), version) { body ->
                // После каждого ответа сверяем согласие до следующего запроса.
                check(synchronized(lock) { generation == epoch && collecting && !offline() })
                post(body)
            }
            // за время запроса настройку могли выключить — стёртое не воскрешаем
            val changed = synchronized(lock) {
                if (generation != epoch || !collecting || result.erase.isEmpty()) {
                    false
                } else {
                    store = (store ?: before) - result.erase.toSet()
                    true
                }
            }
            if (changed) saveNow()
        } finally {
            synchronized(lock) { sending = false }
        }
    }

    /**
     * Один день на сервер. 400 / 413 / 422 — сводку выбрасываем (не бросаем ошибку, день сотрётся); сессия кончилась
     * (401, бан) — `ApiClient` уже вышел из аккаунта, день остаётся; остальное (429, 5xx, нет сети) — день остаётся на потом.
     */
    private suspend fun post(body: SummaryBody) {
        try {
            send(body)
        } catch (error: ApiError) {
            if (DailySummary.isDropped(error.status)) return
            throw error
        }
    }

    // endregion

    companion object {
        const val SAVE_DELAY_MS = 3_000L
        const val START_DELAY_MS = 30_000L
        const val HOUR_MS = 3_600_000L

        /** Сколько изменений хуков держим в очереди, пока файл не прочитан (дальше — теряем: чтение идёт секунды, не часы). */
        const val MAX_QUEUED = 5_000

        /** Где лежит у приложения: `filesDir/telemetry/daily.json`. */
        fun fileInside(filesDir: File): File = File(File(filesDir, "telemetry"), "daily.json")
    }
}
