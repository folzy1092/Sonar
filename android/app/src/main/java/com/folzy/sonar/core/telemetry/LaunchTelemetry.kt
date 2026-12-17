package com.folzy.sonar.core.telemetry

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Чистая модель добровольной статистики. Не подключена к приложению или сети.
// Менять вместе с windows/src/lib/reliability.ts и ios/Sonar/Core/Telemetry/LaunchTelemetry.swift.
@Serializable
internal data class LaunchEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("observation_id") val observationId: String,
    @SerialName("installation_id") val installationId: String,
    val kind: String,
    @SerialName("occurred_at") val occurredAt: Long,
    @SerialName("observation_started_at") val observationStartedAt: Long,
    val platform: String = "android",
    @SerialName("app_version") val appVersion: String,
    @SerialName("build_id") val buildId: String,
    val channel: String,
    @SerialName("os_major") val osMajor: Int,
    @SerialName("device_family") val deviceFamily: String,
    val category: String? = null,
    val fingerprint: String? = null,
)

@Serializable
internal data class LaunchIdentity(
    @SerialName("build_id") val buildId: String,
    @SerialName("installation_id") val installationId: String,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
internal data class LaunchQueue(
    val v: Int = 1,
    val identity: LaunchIdentity? = null,
    val events: List<LaunchEvent> = emptyList(),
)

@Serializable
internal data class LaunchBatch(val v: Int = 1, val events: List<LaunchEvent>)

internal object LaunchTelemetry {
    const val DAY_MS = 86_400_000L
    const val MAX_AGE_MS = 14 * DAY_MS
    const val MAX_DURATION_MS = 7 * DAY_MS
    const val MAX_EVENTS = 100
    const val MAX_BATCH = 50
    private const val FUTURE_MS = 3_600_000L
    private const val MAX_JSON_CHARS = 200_000
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private val version = Regex("[0-9]{1,9}(\\.[0-9]{1,9}){1,3}")
    private val build = Regex("[0-9]{1,20}")
    private val hash = Regex("[0-9a-f]{64}")
    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }

    fun valid(event: LaunchEvent, now: Long): Boolean {
        if (!uuid.matches(event.eventId) || !uuid.matches(event.observationId) || !uuid.matches(event.installationId)) return false
        if (event.occurredAt < now - MAX_AGE_MS || event.occurredAt > now + FUTURE_MS) return false
        if (event.observationStartedAt > event.occurredAt || event.observationStartedAt < event.occurredAt - MAX_DURATION_MS) return false
        if (event.kind == "start" && event.observationStartedAt != event.occurredAt) return false
        if (event.platform != "android" || !version.matches(event.appVersion) || !build.matches(event.buildId)) return false
        if (event.channel !in setOf("release", "beta", "dev") || event.osMajor !in 0..999) return false
        if (event.deviceFamily !in setOf("android_phone", "android_tablet", "other")) return false
        return when (event.kind) {
            "start", "clean" -> event.category == null && event.fingerprint == null
            "crash" -> event.category in setOf("native", "managed", "fatal", "other") &&
                event.fingerprint?.let(hash::matches) == true
            else -> false
        }
    }

    /** Прочитанным данным нельзя доверять, а без явного согласия их нужно стереть. */
    fun restore(raw: String, now: Long, consent: Boolean = false): LaunchQueue {
        if (!consent || raw.length > MAX_JSON_CHARS) return LaunchQueue()
        val parsed = try { json.decodeFromString<LaunchQueue>(raw) } catch (_: SerializationException) {
            return LaunchQueue()
        } catch (_: IllegalArgumentException) { return LaunchQueue() }
        if (parsed.v != 1) return LaunchQueue()
        val identity = parsed.identity?.takeIf {
            build.matches(it.buildId) && uuid.matches(it.installationId) && it.createdAt <= now && now - it.createdAt < MAX_AGE_MS
        }
        val seen = HashSet<String>()
        val events = parsed.events.filter { valid(it, now) && seen.add(it.eventId) }.takeLast(MAX_EVENTS)
        return LaunchQueue(identity = identity, events = events)
    }

    fun encode(queue: LaunchQueue): String = json.encodeToString(queue)

    /** Псевдоним живёт в пределах одной сборки не более 14 дней. */
    fun identity(queue: LaunchQueue, buildId: String, now: Long, newId: () -> String, consent: Boolean = false): LaunchQueue {
        if (!consent) return LaunchQueue()
        if (!build.matches(buildId)) return queue.copy(identity = null)
        val current = queue.identity
        if (current != null && current.buildId == buildId && uuid.matches(current.installationId) &&
            current.createdAt <= now && now - current.createdAt < MAX_AGE_MS) return queue
        val id = newId()
        return queue.copy(identity = if (uuid.matches(id)) LaunchIdentity(buildId, id, now) else null)
    }

    fun enqueue(queue: LaunchQueue, event: LaunchEvent, now: Long, consent: Boolean = false): LaunchQueue {
        if (!consent) return LaunchQueue()
        val validEvents = queue.events.filter { valid(it, now) }.takeLast(MAX_EVENTS)
        if (!valid(event, now) || validEvents.any { it.eventId == event.eventId }) return queue.copy(events = validEvents)
        return queue.copy(events = (validEvents + event).takeLast(MAX_EVENTS))
    }

    /** Исход допустим лишь при достоверной связи с запуском и длительности не более семи суток. */
    fun outcome(start: LaunchEvent, eventId: String, kind: String, at: Long, category: String? = null,
                fingerprint: String? = null): LaunchEvent? {
        if (start.kind != "start" || !valid(start, at) || at < start.occurredAt || at - start.occurredAt > MAX_DURATION_MS) return null
        if (kind !in setOf("clean", "crash")) return null
        val result = start.copy(eventId = eventId, kind = kind, occurredAt = at, category = category, fingerprint = fingerprint)
        return result.takeIf { valid(it, at) }
    }

    fun batch(queue: LaunchQueue, now: Long, online: Boolean, consent: Boolean = false): LaunchBatch? {
        if (!consent || !online) return null
        val events = queue.events.filter { valid(it, now) }.take(MAX_BATCH)
        return events.takeIf { it.isNotEmpty() }?.let { LaunchBatch(events = it) }
    }

    /** Удаляем только события, подтверждённые сервером; остальные остаются для повтора. */
    fun acknowledge(queue: LaunchQueue, ids: Set<String>, consent: Boolean = false): LaunchQueue =
        if (!consent) LaunchQueue() else queue.copy(events = queue.events.filterNot { it.eventId in ids })
}
