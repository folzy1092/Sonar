package com.folzy.sonar.core.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.folzy.sonar.core.account.ApiError
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Добровольная статистика запусков и сбоев (API.md §5ж, контракт v2): жизненный цикл, маркер наблюдения, отправка. Модель,
// очередь и правила — `LaunchTelemetry.kt`. Отдельно от суточной сводки Sonar Mix (`TelemetryLive`).
// Менять вместе с windows/src/lib/reliability.svelte.ts и ios/Sonar/Core/Telemetry/*.
//
// Правила: собираем только при включённом `system.reliability_consent` (умолчание — выкл) и в сборке с номером CI; выключили —
// очередь и маркер стираются сразу. Шлём только при согласии, входе в аккаунт и вне офлайн-режима: после старта и не чаще
// раза в час. Очередь — `filesDir/telemetry/launches.json`, маркер текущего запуска — `launch-marker.json`; в синк не идёт.
//
// Исход прошлого запуска: маркер необработанного исключения (`Thread.setDefaultUncaughtExceptionHandler`, цепочкой к прежнему
// обработчику) главнее; иначе на API 30+ — самое раннее завершение процесса в `getHistoricalProcessExitReasons` не раньше
// старта прошлого наблюдения. Исход пишется только для наблюдения из маркера, а его поля берутся из старта (сборка могла смениться).
//
// Изоляция: всё на [scope] (IO). Состояние и файл очереди — под [lock]; маркер — под своим [markerLock], чтобы обработчик
// сбоя (любой поток) не ждал сеть и не брал общий замок.

/** `system.reliability_consent`: значение хранится на этом устройстве и в синк не уходит. */
class ReliabilityConsent(private val prefs: SharedPreferences) {
    private val flow = MutableStateFlow(prefs.getBoolean(KEY, false))

    val state: StateFlow<Boolean> = flow.asStateFlow()
    val enabled: Boolean get() = flow.value

    fun set(on: Boolean) {
        prefs.edit().putBoolean(KEY, on).apply()
        flow.value = on
    }

    companion object {
        const val KEY = "system.reliability_consent"
    }
}

@Serializable
internal data class MarkerCrash(
    @SerialName("occurred_at") val occurredAt: Long,
    val category: String,
    val fingerprint: String,
)

/** Маркер текущего наблюдения: идентификатор, время старта и сбой, если он случился. */
@Serializable
internal data class LaunchMarker(
    @SerialName("observation_id") val observationId: String,
    @SerialName("started_at") val startedAt: Long,
    val crash: MarkerCrash? = null,
)

internal class LaunchTelemetryLive(
    private val queueFile: File,
    private val markerFile: File,
    private val scope: CoroutineScope,
    private val consent: () -> Boolean,
    private val signedIn: () -> Boolean,
    private val offline: () -> Boolean,
    /** `null` — собирать нельзя (сборка без номера). */
    private val metadata: () -> LaunchMetadata?,
    /** Завершения процессов приложения (только API 30+). */
    private val exits: () -> List<ExitRecord>,
    private val sdk: Int,
    private val send: suspend (LaunchBatch) -> Unit,
    private val consentChanges: Flow<Boolean> = emptyFlow(),
    private val readyChanges: Flow<Boolean> = emptyFlow(),
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Ставить ли обработчик необработанных исключений (в тестах — нет, `recordCrash` зовут напрямую). */
    private val hookCrashes: Boolean = true,
    private val log: (String) -> Unit = {},
) {
    private class Observation(val id: String, val startedAt: Long)

    private val lock = Any()
    private val markerLock = Any()
    private var queue = LaunchQueue()
    private var begun = false
    private var sending = false
    private var started = false
    private var lastAttempt = 0L

    /** Меняется при каждом стирании: ответ на запрос, начатый до него, очередь не трогает. */
    private var epoch = 0

    @Volatile
    private var current: Observation? = null
    private val jobs = ArrayList<Job>()

    /** Очередь, как она сейчас в памяти (тесты). */
    val snapshot: LaunchQueue get() = synchronized(lock) { queue }

    /** Запуск (`SonarApp.onCreate`): обработчик сбоя, слежение за согласием, отправка после старта и раз в час. */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        if (hookCrashes) installCrashHandler()
        jobs += scope.launch {
            consentChanges.collect { on ->
                guarded("наблюдение") {
                    if (on) {
                        begin()
                        flush()
                    } else {
                        wipe()
                    }
                }
            }
        }
        jobs += scope.launch { readyChanges.collect { if (it) guarded("отправка") { flush() } } }
        jobs += scope.launch {
            while (isActive) {
                delay(HOUR_MS)
                guarded("отправка") { flush() }
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            log("статистика запусков: $what не вышло (${e.javaClass.simpleName})")
        }
    }

    // region наблюдение

    /**
     * Начало запуска (один раз за процесс). Порядок: исход прошлого запуска и новый старт кладутся в очередь, очередь
     * сохраняется, и только потом пишется маркер: если запись маркера не удалась, у нового старта просто не будет исхода.
     */
    fun begin() {
        synchronized(lock) {
            if (begun || !consent()) return
            val meta = metadata() ?: return
            val at = now()
            var next = LaunchTelemetry.restore(readText(queueFile), consent = true, now = at)
            readMarker()?.let { next = finishPrevious(next, it, at) }
            val observationId = newId()
            val start = LaunchTelemetry.startEvent(meta, newId(), observationId, at)
            val queued = LaunchTelemetry.enqueue(next, start, consent = true, now = at)
            val tracked = queued.events.any { it.eventId == start.eventId }
            queue = queued.copy(active = start.takeIf { tracked })
            begun = true
            writeAtomic(queueFile, LaunchTelemetry.encode(queue))
            if (!tracked) return
            val observation = Observation(observationId, at)
            synchronized(markerLock) {
                writeAtomic(markerFile, encodeMarker(LaunchMarker(observationId, at)))
                current = observation
            }
        }
    }

    /** Исход прошлого наблюдения (из маркера) — в очередь. Старт берётся у открытого наблюдения или из очереди. */
    private fun finishPrevious(from: LaunchQueue, marker: LaunchMarker, at: Long): LaunchQueue {
        val start = (listOfNotNull(from.active) + from.events).firstOrNull {
            it.kind == "start" && it.observationId == marker.observationId && it.observationStartedAt == marker.startedAt
        } ?: return from
        if (from.events.any { it.observationId == start.observationId && it.kind != "start" }) return from
        val crash = marker.crash?.let { MarkerOutcome("crash", it.occurredAt, it.category, it.fingerprint) }
        val records = if (crash == null && sdk >= 30) safeExits() else emptyList()
        val outcome = LaunchTelemetry.previousOutcome(crash, marker.startedAt, records, sdk) ?: return from
        val event = LaunchTelemetry.outcomeEvent(start, outcome, newId(), at) ?: return from
        return LaunchTelemetry.enqueue(from, event, consent = true, now = at)
    }

    private fun safeExits(): List<ExitRecord> = try {
        exits()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Необработанное исключение текущего процесса: сбой пишется в маркер этого наблюдения. До API 30 маркер не пишется:
     * исходов там нет вовсе. Ничего не бросает.
     */
    fun recordCrash(error: Throwable) {
        try {
            if (sdk < 30) return
            val observation = current ?: return
            if (!consent()) return
            val outcome = LaunchTelemetry.crashOutcome(error, now())
            val category = outcome.category ?: return
            val fingerprint = outcome.fingerprint ?: return
            val marker = LaunchMarker(observation.id, observation.startedAt, MarkerCrash(outcome.occurredAt, category, fingerprint))
            synchronized(markerLock) {
                if (current !== observation) return
                writeAtomic(markerFile, encodeMarker(marker))
            }
        } catch (_: Throwable) {
            // обработчик сбоя не должен падать сам
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                recordCrash(error)
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    /** Согласие выключили: очередь, открытое наблюдение и маркер стираются сразу; включат снова — новое наблюдение. */
    fun wipe() {
        synchronized(lock) {
            epoch += 1
            begun = false
            queue = LaunchQueue()
            deleteQuietly(queueFile)
            synchronized(markerLock) {
                current = null
                deleteQuietly(markerFile)
            }
        }
    }

    // endregion

    // region отправка

    /**
     * Отправка очереди пачками. После ответа сервера (200, 400, 413, 422) события пачки снимаются; ошибка (429, 5xx, сеть,
     * 401) пробрасывается, очередь остаётся. Не чаще раза в час за процесс; без согласия, входа или в офлайне — молча выходим.
     */
    suspend fun flush() {
        synchronized(lock) {
            if (sending || !begun || !consent() || !signedIn() || offline()) return
            val at = now()
            if (lastAttempt != 0L && at - lastAttempt < HOUR_MS) return
            lastAttempt = at
            sending = true
        }
        try {
            repeat(MAX_BATCHES_PER_FLUSH) {
                val (batch, generation) = synchronized(lock) {
                    queue = queue.copy(events = LaunchTelemetry.prune(queue.events, now()))
                    LaunchTelemetry.takeBatch(queue.events) to epoch
                }
                if (batch.isEmpty()) return
                post(batch)
                synchronized(lock) {
                    if (epoch != generation || !consent()) return
                    queue = LaunchTelemetry.acknowledge(queue, batch.map { it.eventId })
                    writeAtomic(queueFile, LaunchTelemetry.encode(queue))
                }
            }
        } finally {
            synchronized(lock) { sending = false }
        }
    }

    private suspend fun post(batch: List<LaunchEvent>) {
        try {
            send(LaunchTelemetry.batchBody(batch))
        } catch (error: ApiError) {
            if (LaunchTelemetry.isDropped(error.status)) return
            throw error
        }
    }

    // endregion

    // region файлы

    private fun readMarker(): LaunchMarker? = synchronized(markerLock) {
        val text = readText(markerFile) ?: return null
        if (text.length > MAX_MARKER_CHARS) return null
        val marker = try {
            markerJson.decodeFromString<LaunchMarker>(text)
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val crash = marker.crash
        val crashOk = crash == null || (LaunchTelemetry.isCategory(crash.category) && LaunchTelemetry.isHash(crash.fingerprint))
        marker.takeIf { LaunchTelemetry.isUuid(it.observationId) && it.startedAt >= 0 && crashOk }
    }

    private fun encodeMarker(marker: LaunchMarker): String = markerJson.encodeToString(marker)

    private fun readText(file: File): String? = try {
        if (file.isFile && file.length() <= MAX_FILE_BYTES) file.readText(Charsets.UTF_8) else null
    } catch (_: IOException) {
        null
    }

    private fun deleteQuietly(file: File) {
        try {
            file.delete()
            File(file.parentFile, file.name + ".tmp").delete()
        } catch (_: SecurityException) {
            // не стёрлось — следующая запись всё равно перезапишет
        }
    }

    private fun writeAtomic(target: File, text: String) {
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
            log("статистика запусков: файл не записался")
        }
    }

    // endregion

    companion object {
        const val HOUR_MS = 3_600_000L

        /** За один проход отправки; лимит аккаунта на сервере — 60 запросов в час, очередь вмещает 100 событий. */
        const val MAX_BATCHES_PER_FLUSH = 5
        private const val MAX_MARKER_CHARS = 2_000
        private const val MAX_FILE_BYTES = 400_000L
        private val markerJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }

        fun queueInside(filesDir: File): File = File(File(filesDir, "telemetry"), "launches.json")
        fun markerInside(filesDir: File): File = File(File(filesDir, "telemetry"), "launch-marker.json")
    }
}

/** Всё, что для статистики запусков знает только Android. */
internal object LaunchPlatform {
    /** Завершения процессов приложения, без дочерних процессов других имён (API 30+; раньше — пусто). */
    fun exitRecords(context: Context): List<ExitRecord> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        return manager.getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .filter { it.processName == context.packageName }
            .map { ExitRecord(it.reason, it.timestamp) }
    }

    fun smallestWidthDp(context: Context): Int = context.resources.configuration.smallestScreenWidthDp
}
