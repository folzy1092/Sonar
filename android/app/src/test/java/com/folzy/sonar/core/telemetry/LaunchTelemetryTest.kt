package com.folzy.sonar.core.telemetry

import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LaunchTelemetryTest {
    private val now = 2_000_000_000_000L
    private fun id() = UUID.randomUUID().toString()
    private fun event() = LaunchEvent(
        eventId = id(), observationId = id(), installationId = id(), kind = "start", occurredAt = now,
        observationStartedAt = now,
        appVersion = "1.0.1", buildId = "1442", channel = "release", osMajor = 15, deviceFamily = "android_phone",
    )

    @Test fun consentDefaultsToOffAndRestorationClearsPendingData() {
        val q = LaunchQueue(events = listOf(event()))
        val raw = LaunchTelemetry.encode(q)
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw, now))
        assertEquals(q, LaunchTelemetry.restore(raw, now, consent = true))
        assertEquals(LaunchQueue(), LaunchTelemetry.enqueue(q, event(), now))
        assertEquals(LaunchQueue(), LaunchTelemetry.acknowledge(q, emptySet()))
        assertNull(LaunchTelemetry.batch(q, now, online = true))
    }

    @Test fun eventValidationMatchesServerContract() {
        val e = event()
        assertTrue(LaunchTelemetry.valid(e, now))
        assertFalse(LaunchTelemetry.valid(e.copy(appVersion = "1"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(appVersion = "1.2.3.4.5"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(appVersion = "1234567890.1"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(buildId = "a"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(channel = "unknown"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(deviceFamily = "iphone"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(eventId = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(occurredAt = now - LaunchTelemetry.MAX_AGE_MS - 1), now))
        assertFalse(LaunchTelemetry.valid(e.copy(occurredAt = now + 3_600_001), now))
        assertFalse(LaunchTelemetry.valid(e.copy(category = "fatal"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(observationStartedAt = now - 1), now))
        assertFalse(LaunchTelemetry.valid(e.copy(observationStartedAt = now + 1), now))
        assertFalse(LaunchTelemetry.valid(e.copy(kind = "crash", category = "fatal", fingerprint = "x"), now))
    }

    @Test fun unknownFieldsAreRejectedAndQueueSizeIsBounded() {
        val raw = LaunchTelemetry.encode(LaunchQueue(events = listOf(event())))
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw.dropLast(1) + ",\"path\":\"private\"}", now, true))
        var q = LaunchQueue()
        repeat(110) { q = LaunchTelemetry.enqueue(q, event(), now, consent = true) }
        assertEquals(100, q.events.size)
        assertEquals(100, LaunchTelemetry.restore(LaunchTelemetry.encode(q), now, true).events.size)
        assertEquals(q, LaunchTelemetry.enqueue(q, q.events.last(), now, consent = true))
    }

    @Test fun identityRotatesForBuildAndAgeAndRefusalWipesIt() {
        val first = LaunchTelemetry.identity(LaunchQueue(), "1442", now, ::id, true)
        assertNotNull(first.identity)
        assertEquals(first.identity, LaunchTelemetry.identity(first, "1442", now + 1, ::id, true).identity)
        val newBuild = LaunchTelemetry.identity(first, "1443", now + 1, ::id, true)
        assertTrue(newBuild.identity?.installationId != first.identity?.installationId)
        val expired = LaunchTelemetry.identity(first, "1442", now + LaunchTelemetry.MAX_AGE_MS, ::id, true)
        assertTrue(expired.identity?.installationId != first.identity?.installationId)
        assertEquals(LaunchQueue(), LaunchTelemetry.identity(first, "1442", now, ::id))
    }

    @Test fun confirmedOutcomesRespectSevenDaysAndDoNotIncludeLogData() {
        val start = event()
        val crash = LaunchTelemetry.outcome(start, id(), "crash", now + LaunchTelemetry.MAX_DURATION_MS,
            "native", "a".repeat(64))
        assertNotNull(crash)
        assertEquals(start.observationId, crash.observationId)
        assertEquals(start.observationStartedAt, crash.observationStartedAt)
        assertNull(LaunchTelemetry.outcome(start, id(), "clean", now + LaunchTelemetry.MAX_DURATION_MS + 1))
        assertNull(LaunchTelemetry.outcome(start, id(), "clean", now - 1))
        assertNull(LaunchTelemetry.outcome(start, id(), "crash", now, "native", "private path"))
        assertNull(LaunchTelemetry.outcome(start, id(), "start", now))
    }

    @Test fun delayedOutcomeCarriesTheStartAndUsesItsOwnDeliveryWindow() {
        val start = event()
        val atLimit = assertNotNull(LaunchTelemetry.outcome(start, id(), "clean", now + LaunchTelemetry.MAX_DURATION_MS))
        assertEquals(now, atLimit.observationStartedAt)
        val deliveryTime = now + LaunchTelemetry.MAX_DURATION_MS + LaunchTelemetry.MAX_AGE_MS
        assertTrue(LaunchTelemetry.valid(atLimit, deliveryTime))
        assertFalse(LaunchTelemetry.valid(atLimit, deliveryTime + 1))
        assertFalse(LaunchTelemetry.valid(atLimit.copy(observationStartedAt = now - 1), deliveryTime))
        assertFalse(LaunchTelemetry.valid(atLimit.copy(observationStartedAt = atLimit.occurredAt + 1), deliveryTime))
        val raw = LaunchTelemetry.encode(LaunchQueue(events = listOf(atLimit)))
        assertTrue(raw.contains("\"observation_started_at\":$now"))
        assertEquals(listOf(atLimit), LaunchTelemetry.restore(raw, deliveryTime, true).events)
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw.replace(",\"observation_started_at\":$now", ""), deliveryTime, true))
    }

    @Test fun offlineHasNoBatchAndAcknowledgementOnlyRemovesConfirmedIds() {
        val events = List(60) { event() }
        val q = LaunchQueue(events = events)
        assertNull(LaunchTelemetry.batch(q, now, online = false, consent = true))
        val batch = assertNotNull(LaunchTelemetry.batch(q, now, online = true, consent = true))
        assertEquals(50, batch.events.size)
        val remaining = LaunchTelemetry.acknowledge(q, batch.events.map { it.eventId }.toSet(), consent = true)
        assertEquals(events.drop(50), remaining.events)
    }
}
