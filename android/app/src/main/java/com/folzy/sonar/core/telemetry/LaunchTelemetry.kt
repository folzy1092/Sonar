package com.folzy.sonar.core.telemetry

import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

// Чистая модель добровольной статистики запусков и сбоев (API.md §5ж, контракт v2): события, очередь, пачки, исходы,
// отпечаток. Идентификатора установки нет — псевдоним считает сервер. Жизненный цикл и сеть — `LaunchTelemetryLive.kt`.
// Правила очереди и вытеснения — общие для ПК, iPhone и Android: менять в обоих местах
// (windows/src/lib/reliability.ts, ios/Sonar/Core/Telemetry/*, этот файл).
@Serializable
internal data class LaunchEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("observation_id") val observationId: String,
    val kind: String,
    @SerialName("occurred_at") val occurredAt: Long,
    @SerialName("observation_started_at") val observationStartedAt: Long,
    val platform: String = LaunchTelemetry.PLATFORM,
    @SerialName("app_version") val appVersion: String,
    @SerialName("build_id") val buildId: String,
    val channel: String,
    @SerialName("os_major") val osMajor: Int,
    @SerialName("device_family") val deviceFamily: String,
    val category: String? = null,
    val fingerprint: String? = null,
)

/** Очередь на диске: события к отправке и открытое наблюдение (старт без исхода — он нужен, даже когда старт уже принят). */
@Serializable
internal data class LaunchQueue(
    val v: Int = LaunchTelemetry.QUEUE_VERSION,
    val events: List<LaunchEvent> = emptyList(),
    val active: LaunchEvent? = null,
)

@Serializable
internal data class LaunchBatch(val v: Int = LaunchTelemetry.QUEUE_VERSION, val events: List<LaunchEvent>)

/** Что одинаково для всех событий этого запуска. */
internal data class LaunchMetadata(
    val appVersion: String,
    val buildId: String,
    val channel: String,
    val osMajor: Int,
    val deviceFamily: String,
)

/** Исход прошлого запуска: из маркера сбоя или из `getHistoricalProcessExitReasons`. */
internal data class MarkerOutcome(
    val kind: String,
    val occurredAt: Long,
    val category: String? = null,
    val fingerprint: String? = null,
)

/** Запись истории завершений процесса (`ApplicationExitInfo`) — только то, что нужно сопоставлению. */
internal data class ExitRecord(val reason: Int, val timestamp: Long)

/** Что исход Android-причины значит для статистики: `clean` или `crash` с категорией и именем причины для отпечатка. */
internal data class ExitVerdict(val kind: String, val category: String? = null, val name: String? = null)

/** Своя часть сбоя: тип исключения и до пяти кадров собственного кода. */
internal data class CrashSignature(val type: String, val frames: List<String>)

internal object LaunchTelemetry {
    const val PLATFORM = "android"
    const val QUEUE_VERSION = 2
    const val DAY_MS = 86_400_000L
    const val MAX_AGE_MS = 14 * DAY_MS

    /** Исход допускается не позже 7 суток после старта; столько же клиент держит незакрытое наблюдение. */
    const val MAX_OUTCOME_DELAY_MS = 7 * DAY_MS
    const val MAX_OPEN_MS = MAX_OUTCOME_DELAY_MS

    /** Сервер принимает событие не позже текущего времени плюс 5 минут. */
    const val MAX_FUTURE_MS = 5 * 60 * 1000L
    const val MAX_EVENTS = 100
    const val MAX_BATCH_EVENTS = 50
    const val MAX_BATCH_BYTES = 32 * 1024
    const val MAX_FRAMES = 5
    const val OWN_PACKAGE = "com.folzy.sonar."
    private const val MAX_RAW_CHARS = 200_000
    private const val MAX_NAME_CHARS = 200
    private const val MAX_CAUSE_DEPTH = 8
    private const val TABLET_MIN_DP = 600

    // Локальная сборка: Gradle ставит versionCode 1, когда нет номера CI (`SONAR_BUILD`); номера CI — тысячи.
    private const val LOCAL_BUILD_CODE = 1

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private val version = Regex("[0-9]{1,9}(\\.[0-9]{1,9}){1,3}")
    private val build = Regex("[0-9]{1,20}")
    private val hash = Regex("[0-9a-f]{64}")
    private val safeName = Regex("[A-Za-z0-9_.\$<>-]{1,$MAX_NAME_CHARS}")
    private val categories = setOf("native", "managed", "fatal", "other")
    private val channels = setOf("release", "beta", "dev")
    private val families = setOf("android_phone", "android_tablet", "other")
    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }

    fun isUuid(value: String): Boolean = uuid.matches(value)
    fun isHash(value: String): Boolean = hash.matches(value)
    fun isCategory(value: String?): Boolean = value in categories

    // region метаданные

    /** `versionCode` строкой; сборка без номера (0, локальная) — `null`, ничего не собираем. */
    fun buildId(versionCode: Int): String? = if (versionCode <= LOCAL_BUILD_CODE) null else versionCode.toString()

    /** Целая часть `Build.VERSION.RELEASE` («15», «12.1»); не разобралось — 0. */
    fun osMajor(release: String?): Int =
        release?.trim()?.takeWhile { it in '0'..'9' }?.takeIf { it.isNotEmpty() && it.length <= 3 }?.toIntOrNull() ?: 0

    /** Наименьшая сторона ≥ 600 dp — планшет; размер неизвестен — `other`. */
    fun deviceFamily(smallestWidthDp: Int): String = when {
        smallestWidthDp <= 0 -> "other"
        smallestWidthDp >= TABLET_MIN_DP -> "android_tablet"
        else -> "android_phone"
    }

    /** Метаданные запуска; `null` — собирать нельзя (нет номера сборки, кривая версия или канал). */
    fun metadata(versionName: String, versionCode: Int, channel: String, release: String?, smallestWidthDp: Int): LaunchMetadata? {
        val buildId = buildId(versionCode) ?: return null
        if (!version.matches(versionName) || channel !in channels) return null
        return LaunchMetadata(versionName, buildId, channel, osMajor(release), deviceFamily(smallestWidthDp))
    }

    // endregion

    // region события

    fun valid(event: LaunchEvent, now: Long): Boolean {
        if (!uuid.matches(event.eventId) || !uuid.matches(event.observationId)) return false
        val started = event.observationStartedAt
        if (started < 0 || now - started > MAX_AGE_MS) return false
        if (started > event.occurredAt || event.occurredAt > now + MAX_FUTURE_MS) return false
        if (event.occurredAt - started > MAX_OUTCOME_DELAY_MS) return false
        if (event.kind == "start" && started != event.occurredAt) return false
        if (event.platform != PLATFORM || !version.matches(event.appVersion) || event.appVersion.length > 32) return false
        if (!build.matches(event.buildId) || event.channel !in channels || event.osMajor !in 0..999) return false
        if (event.deviceFamily !in families) return false
        return when (event.kind) {
            "start", "clean" -> event.category == null && event.fingerprint == null
            "crash" -> event.category in categories && event.fingerprint?.let(hash::matches) == true
            else -> false
        }
    }

    /** Незакрытое наблюдение: старт без исхода, не старше 7 суток. */
    fun open(event: LaunchEvent?, now: Long): Boolean =
        event != null && valid(event, now) && event.kind == "start" && now - event.occurredAt <= MAX_OPEN_MS

    fun startEvent(meta: LaunchMetadata, eventId: String, observationId: String, startedAt: Long) = LaunchEvent(
        eventId = eventId, observationId = observationId, kind = "start", occurredAt = startedAt,
        observationStartedAt = startedAt, appVersion = meta.appVersion, buildId = meta.buildId, channel = meta.channel,
        osMajor = meta.osMajor, deviceFamily = meta.deviceFamily,
    )

    /**
     * Событие исхода для открытого наблюдения: поля берутся из его старта (сборка могла смениться), исход — из маркера или
     * истории завершений. `null`, если исход раньше старта, позже 7 суток после него, из будущего или наблюдение просрочено.
     */
    fun outcomeEvent(start: LaunchEvent, outcome: MarkerOutcome, eventId: String, now: Long): LaunchEvent? {
        if (start.kind != "start") return null
        val delay = outcome.occurredAt - start.observationStartedAt
        if (delay < 0 || delay > MAX_OUTCOME_DELAY_MS || outcome.occurredAt > now + MAX_FUTURE_MS) return null
        if (now - start.observationStartedAt > MAX_OPEN_MS) return null
        val base = start.copy(eventId = eventId, occurredAt = outcome.occurredAt)
        val result = when (outcome.kind) {
            "clean" -> base.copy(kind = "clean", category = null, fingerprint = null)
            "crash" -> base.copy(kind = "crash", category = outcome.category, fingerprint = outcome.fingerprint)
            else -> return null
        }
        return result.takeIf { valid(it, now) }
    }

    // endregion

    // region очередь

    fun emptyQueue() = LaunchQueue()

    /** Вытеснение при переполнении: целиком самое старое наблюдение, наблюдения со сбоем — в последнюю очередь. */
    fun evict(events: List<LaunchEvent>): List<LaunchEvent> {
        var rest = events
        while (rest.size > MAX_EVENTS) {
            val crashed = rest.filter { it.kind == "crash" }.map { it.observationId }.toSet()
            val started = LinkedHashMap<String, Long>()
            for (event in rest) started.putIfAbsent(event.observationId, event.observationStartedAt)
            val ids = started.keys.toList()
            val pool = ids.filter { it !in crashed }.ifEmpty { ids }
            // при равных временах — тот, кто раньше попал в очередь
            val victim = pool.reduce { a, b -> if (started.getValue(b) < started.getValue(a)) b else a }
            rest = rest.filter { it.observationId != victim }
        }
        return rest
    }

    /** Оставить проверенные события без дублей (по порядку), затем уложить в лимит 100. */
    fun prune(events: List<LaunchEvent>, now: Long): List<LaunchEvent> {
        val ids = HashSet<String>()
        return evict(events.filter { valid(it, now) && ids.add(it.eventId) })
    }

    /** Нет согласия, очередь старой версии (v1 с псевдонимом установки) или мусор — пустая очередь. */
    fun restore(raw: String?, consent: Boolean, now: Long): LaunchQueue {
        if (!consent || raw.isNullOrEmpty() || raw.length > MAX_RAW_CHARS) return LaunchQueue()
        val parsed = try {
            json.decodeFromString<LaunchQueue>(raw)
        } catch (_: SerializationException) {
            return LaunchQueue()
        } catch (_: IllegalArgumentException) {
            return LaunchQueue()
        }
        if (parsed.v != QUEUE_VERSION) return LaunchQueue()
        return LaunchQueue(events = prune(parsed.events, now), active = parsed.active?.takeIf { open(it, now) })
    }

    fun encode(queue: LaunchQueue): String = json.encodeToString(queue)

    /** Очередь с событием; без согласия, при неверном событии или повторе — очередь как была (без согласия — пустая). */
    fun enqueue(queue: LaunchQueue, event: LaunchEvent, consent: Boolean, now: Long): LaunchQueue {
        if (!consent) return LaunchQueue()
        if (!valid(event, now) || queue.events.any { it.eventId == event.eventId }) return queue
        return queue.copy(events = prune(queue.events + event, now))
    }

    /** Убираем лишь отправленные события; добавленные во время запроса остаются. */
    fun acknowledge(queue: LaunchQueue, eventIds: Collection<String>): LaunchQueue {
        val ids = eventIds.toSet()
        return queue.copy(events = queue.events.filterNot { it.eventId in ids })
    }

    // endregion

    // region пачки и ответы

    fun batchBody(events: List<LaunchEvent>) = LaunchBatch(events = events)

    fun encodeBatch(batch: LaunchBatch): String = json.encodeToString(batch)

    /** Тело запроса для общего клиента (`ApiClient`): тот же компактный JSON, что считает размер пачки. */
    fun batchJson(batch: LaunchBatch): JsonElement = json.encodeToJsonElement(batch)

    private fun byteLength(batch: LaunchBatch): Int = encodeBatch(batch).toByteArray(Charsets.UTF_8).size

    /** Первая пачка очереди: не больше 50 событий и 32 КиБ JSON. */
    fun takeBatch(events: List<LaunchEvent>): List<LaunchEvent> {
        val batch = ArrayList<LaunchEvent>()
        for (event in events) {
            if (batch.size >= MAX_BATCH_EVENTS) break
            if (byteLength(batchBody(batch + event)) > MAX_BATCH_BYTES) break
            batch.add(event)
        }
        return batch
    }

    /** Пачку снимаем с очереди после `200`, `413`, `422` и `400`; `429`, `5xx`, `401`, сеть — оставляем. */
    fun isDropped(status: Int): Boolean = status == 400 || status == 413 || status == 422

    // endregion

    // region исходы и отпечаток

    /**
     * `REASON_*` из `getHistoricalProcessExitReasons` → исход (API.md §5ж). Сбой: CRASH → managed, CRASH_NATIVE → native,
     * ANR, EXCESSIVE_RESOURCE_USAGE, INITIALIZATION_FAILURE → fatal. Штатно: EXIT_SELF, USER_REQUESTED, USER_STOPPED,
     * LOW_MEMORY, FREEZER, PACKAGE_UPDATED, PACKAGE_STATE_CHANGE, PERMISSION_CHANGE, DEPENDENCY_DIED. Прочее — без исхода.
     * Числа — значения `ApplicationExitInfo.REASON_*` (часть из них новее нашего minSdk, поэтому не ссылки).
     */
    fun exitVerdict(reason: Int): ExitVerdict? = when (reason) {
        4 -> ExitVerdict("crash", "managed", "CRASH")
        5 -> ExitVerdict("crash", "native", "CRASH_NATIVE")
        6 -> ExitVerdict("crash", "fatal", "ANR")
        9 -> ExitVerdict("crash", "fatal", "EXCESSIVE_RESOURCE_USAGE")
        7 -> ExitVerdict("crash", "fatal", "INITIALIZATION_FAILURE")
        1, 10, 11, 3, 14, 16, 15, 8, 12 -> ExitVerdict("clean")
        else -> null
    }

    /**
     * `sha256_hex("v1|android|<category>|<type>|<frame1>|…|<frameN>")`. Кадров нет — строка кончается на `|<type>|`
     * (как у ПК). Без сообщений, номеров строк и значений.
     */
    fun fingerprint(category: String, type: String, frames: List<String>): String {
        val text = "v1|$PLATFORM|$category|$type|" + frames.take(MAX_FRAMES).joinToString("|")
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Тип и кадры необработанного исключения. Берём самую глубокую причину (обёртки вроде «Unable to start activity» в один
     * тип не склеивают разные сбои); кадры — только `com.folzy.sonar.*` как `класс::метод`, не больше пяти.
     */
    fun signature(error: Throwable): CrashSignature {
        var root: Throwable = error
        var depth = 0
        while (depth++ < MAX_CAUSE_DEPTH) root = root.cause?.takeIf { it !== root } ?: break
        val type = root.javaClass.name.takeIf(safeName::matches) ?: "unknown"
        val frames = root.stackTrace.asSequence()
            .filter { it.className.startsWith(OWN_PACKAGE) }
            .filter { safeName.matches(it.className) && safeName.matches(it.methodName) }
            .map { "${it.className}::${it.methodName}" }
            .take(MAX_FRAMES)
            .toList()
        return CrashSignature(type, frames)
    }

    /** Исход сбоя по необработанному исключению: managed, отпечаток из подписи. */
    fun crashOutcome(error: Throwable, at: Long): MarkerOutcome {
        val signature = signature(error)
        return MarkerOutcome("crash", at, "managed", fingerprint("managed", signature.type, signature.frames))
    }

    /**
     * Исход прошлого запуска. До API 30 исхода нет вовсе (даже при маркере сбоя): без причин завершения штатный выход не
     * отличить, а одни сбои занизили бы долю запусков без сбоев. С API 30 маркер необработанного исключения главнее; иначе —
     * самое раннее завершение процесса не раньше старта прошлого наблюдения (`timestamp ≥ started_at`): наш процесс с тех
     * пор был только один, текущий ещё жив.
     */
    fun previousOutcome(markerCrash: MarkerOutcome?, startedAt: Long, exits: List<ExitRecord>, sdk: Int): MarkerOutcome? {
        if (sdk < 30) return null
        if (markerCrash != null) return markerCrash
        val exit = exits.filter { it.timestamp >= startedAt }.minByOrNull { it.timestamp } ?: return null
        val verdict = exitVerdict(exit.reason) ?: return null
        if (verdict.kind == "clean") return MarkerOutcome("clean", exit.timestamp)
        val category = verdict.category ?: return null
        val name = verdict.name ?: return null
        return MarkerOutcome("crash", exit.timestamp, category, fingerprint(category, name, emptyList()))
    }

    // endregion
}
