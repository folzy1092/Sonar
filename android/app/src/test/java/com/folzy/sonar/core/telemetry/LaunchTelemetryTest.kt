package com.folzy.sonar.core.telemetry

import java.security.MessageDigest
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Контракт v2 (API.md §5ж): метаданные, события, вытеснение очереди, пачки, исходы по `REASON_*` и отпечаток сбоя.

class LaunchTelemetryTest {
    private val now = 2_000_000_000_000L
    private val day = LaunchTelemetry.DAY_MS
    private fun id() = UUID.randomUUID().toString()
    private val meta = LaunchMetadata("1.0.1", "1442", "release", 15, "android_phone")
    private fun start(at: Long = now, observation: String = id()) =
        LaunchTelemetry.startEvent(meta, id(), observation, at)

    private fun crash(of: LaunchEvent, at: Long = of.occurredAt) = of.copy(
        eventId = id(), kind = "crash", occurredAt = at, category = "managed", fingerprint = "a".repeat(64),
    )

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun error(message: String, line: Int, vararg frames: Pair<String, String>): Throwable =
        IllegalStateException(message).also { e ->
            e.stackTrace = frames.map { (cls, method) -> StackTraceElement(cls, method, "File.kt", line) }.toTypedArray()
        }

    // region метаданные

    @Test fun buildWithoutNumberCollectsNothing() {
        assertNull(LaunchTelemetry.buildId(0))
        assertNull(LaunchTelemetry.buildId(1))
        assertEquals("1442", LaunchTelemetry.buildId(1442))
        assertNull(LaunchTelemetry.metadata("1.0.1", 0, "release", "15", 400))
        assertNull(LaunchTelemetry.metadata("1.0.1", 1, "release", "15", 400))
        assertNull(LaunchTelemetry.metadata("dev", 1442, "release", "15", 400))
        assertNull(LaunchTelemetry.metadata("1.0.1", 1442, "stable", "15", 400))
        assertEquals(meta, LaunchTelemetry.metadata("1.0.1", 1442, "release", "15", 400))
    }

    @Test fun osMajorIsIntegerPartOfReleaseOrZero() {
        assertEquals(15, LaunchTelemetry.osMajor("15"))
        assertEquals(12, LaunchTelemetry.osMajor("12.1"))
        assertEquals(0, LaunchTelemetry.osMajor("Q"))
        assertEquals(0, LaunchTelemetry.osMajor(""))
        assertEquals(0, LaunchTelemetry.osMajor(null))
        assertEquals(0, LaunchTelemetry.osMajor("12345"))
    }

    @Test fun deviceFamilyDependsOnSmallestSide() {
        assertEquals("android_phone", LaunchTelemetry.deviceFamily(599))
        assertEquals("android_tablet", LaunchTelemetry.deviceFamily(600))
        assertEquals("other", LaunchTelemetry.deviceFamily(0))
    }

    // endregion

    // region события

    @Test fun eventValidationMatchesServerContract() {
        val e = start()
        assertTrue(LaunchTelemetry.valid(e, now))
        assertFalse(LaunchTelemetry.valid(e.copy(appVersion = "1"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(appVersion = "1.2.3.4.5"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(buildId = "a"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(channel = "stable"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(deviceFamily = "iphone"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(platform = "ios"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(osMajor = 1000), now))
        assertFalse(LaunchTelemetry.valid(e.copy(eventId = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(category = "fatal"), now))
        assertFalse(LaunchTelemetry.valid(e.copy(observationStartedAt = now - 1), now))
        assertFalse(LaunchTelemetry.valid(crash(e).copy(fingerprint = "x"), now))
        assertFalse(LaunchTelemetry.valid(crash(e).copy(category = "other-thing"), now))
        assertTrue(LaunchTelemetry.valid(crash(e), now))
    }

    @Test fun eventWindowsAreFourteenDaysSevenDaysAndFiveMinutesAhead() {
        val e = start()
        assertTrue(LaunchTelemetry.valid(e, now + LaunchTelemetry.MAX_AGE_MS))
        assertFalse(LaunchTelemetry.valid(e, now + LaunchTelemetry.MAX_AGE_MS + 1))
        assertTrue(LaunchTelemetry.valid(e.copy(eventId = id(), kind = "clean", observationStartedAt = now - 1, occurredAt = now), now))
        assertTrue(LaunchTelemetry.valid(e.copy(occurredAt = now + LaunchTelemetry.MAX_FUTURE_MS, kind = "clean", observationStartedAt = now), now))
        assertFalse(LaunchTelemetry.valid(e.copy(occurredAt = now + LaunchTelemetry.MAX_FUTURE_MS + 1, kind = "clean"), now))
        val late = e.copy(kind = "clean", occurredAt = now + 7 * day)
        assertTrue(LaunchTelemetry.valid(late, now + 7 * day))
        assertFalse(LaunchTelemetry.valid(late.copy(occurredAt = now + 7 * day + 1), now + 8 * day))
    }

    @Test fun openObservationLivesSevenDays() {
        val e = start()
        assertTrue(LaunchTelemetry.open(e, now + 7 * day))
        assertFalse(LaunchTelemetry.open(e, now + 7 * day + 1))
        assertFalse(LaunchTelemetry.open(crash(e), now))
        assertFalse(LaunchTelemetry.open(null, now))
    }

    @Test fun outcomeCarriesStartFieldsAndRespectsWindow() {
        val old = start()
        val crashed = assertNotNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("crash", now + 5, "native", "b".repeat(64)), id(), now + 10))
        assertEquals(old.observationId, crashed.observationId)
        assertEquals(old.buildId, crashed.buildId)
        assertEquals(now, crashed.observationStartedAt)
        assertEquals("native", crashed.category)
        assertNotNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("clean", now + 7 * day), id(), now + 7 * day))
        assertNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("clean", now + 7 * day + 1), id(), now + 7 * day + 1))
        assertNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("clean", now - 1), id(), now))
        assertNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("clean", now + day), id(), now))
        assertNull(LaunchTelemetry.outcomeEvent(old, MarkerOutcome("crash", now, "nope", "b".repeat(64)), id(), now))
        assertNull(LaunchTelemetry.outcomeEvent(crash(old), MarkerOutcome("clean", now), id(), now))
    }

    // endregion

    // region очередь

    @Test fun overflowDropsTheWholeOldestObservationAndKeepsCrashesLast() {
        val oldest = start(now - 5 * day)
        val oldCrashed = start(now - 6 * day)
        val events = mutableListOf(oldCrashed, crash(oldCrashed), oldest, crash(oldest).copy(kind = "clean", category = null, fingerprint = null))
        repeat(98) { events.add(start(now - 4 * day + it)) }
        assertEquals(102, events.size)
        val kept = LaunchTelemetry.evict(events)
        assertEquals(100, kept.size)
        assertTrue(kept.none { it.observationId == oldest.observationId }, "самое старое без сбоя уходит целиком")
        assertTrue(kept.any { it.observationId == oldCrashed.observationId && it.kind == "crash" })
    }

    @Test fun overflowWithOnlyCrashesDropsTheOldestCrashedObservation() {
        val first = start(now - 3 * day)
        val events = mutableListOf(first, crash(first))
        repeat(50) { val s = start(now - day + it); events += listOf(s, crash(s)) }
        val kept = LaunchTelemetry.evict(events)
        assertEquals(100, kept.size)
        assertTrue(kept.none { it.observationId == first.observationId })
    }

    @Test fun enqueueBoundsQueueToHundredAndSkipsDuplicatesAndWithoutConsent() {
        var q = LaunchQueue()
        repeat(110) { q = LaunchTelemetry.enqueue(q, start(now - it), true, now) }
        assertEquals(100, q.events.size)
        assertEquals(q, LaunchTelemetry.enqueue(q, q.events.last(), true, now))
        assertEquals(LaunchQueue(), LaunchTelemetry.enqueue(q, start(), false, now))
        assertEquals(q, LaunchTelemetry.enqueue(q, start().copy(buildId = "x"), true, now))
    }

    @Test fun restoreDropsExpiredAndOldFormats() {
        val fresh = start()
        val stale = start(now - 15 * day)
        val raw = LaunchTelemetry.encode(LaunchQueue(events = listOf(fresh, stale), active = fresh))
        val restored = LaunchTelemetry.restore(raw, true, now)
        assertEquals(listOf(fresh), restored.events)
        assertEquals(fresh, restored.active)
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw, false, now))
        assertNull(LaunchTelemetry.restore(raw, true, now + 8 * day).active, "открытое наблюдение держим 7 суток")
        // очередь v1 с псевдонимом установки отбрасывается целиком
        val v1 = """{"v":1,"identity":{"build_id":"1442","installation_id":"${id()}","created_at":$now},"events":[]}"""
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(v1, true, now))
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw.replace("\"v\":2", "\"v\":1"), true, now))
        assertEquals(LaunchQueue(), LaunchTelemetry.restore(raw.dropLast(1) + ",\"path\":\"private\"}", true, now))
        assertEquals(LaunchQueue(), LaunchTelemetry.restore("{", true, now))
    }

    @Test fun encodedEventHasNoInstallationIdAndOmitsNullCategory() {
        val raw = LaunchTelemetry.encodeBatch(LaunchTelemetry.batchBody(listOf(start())))
        assertTrue(raw.startsWith("{\"v\":2,\"events\":["))
        assertFalse(raw.contains("installation_id"))
        assertFalse(raw.contains("category"))
        assertTrue(raw.contains("\"platform\":\"android\""))
    }

    // endregion

    // region пачки

    @Test fun batchHoldsAtMostFiftyEvents() {
        val events = List(60) { start(now - it) }
        assertEquals(events.take(50), LaunchTelemetry.takeBatch(events))
    }

    @Test fun batchHoldsAtMost32KiB() {
        val fat = List(50) { start().copy(appVersion = "1." + "0".repeat(1_000)) }
        val batch = LaunchTelemetry.takeBatch(fat)
        assertTrue(batch.isNotEmpty() && batch.size < 50)
        val size = { events: List<LaunchEvent> ->
            LaunchTelemetry.encodeBatch(LaunchTelemetry.batchBody(events)).toByteArray().size
        }
        assertTrue(size(batch) <= LaunchTelemetry.MAX_BATCH_BYTES)
        assertTrue(size(fat.take(batch.size + 1)) > LaunchTelemetry.MAX_BATCH_BYTES)
    }

    @Test fun acknowledgementRemovesOnlyConfirmedEvents() {
        val events = List(60) { start(now - it) }
        val q = LaunchQueue(events = events)
        val rest = LaunchTelemetry.acknowledge(q, events.take(50).map { it.eventId })
        assertEquals(events.drop(50), rest.events)
    }

    @Test fun responsesThatDropTheBatch() {
        listOf(400, 413, 422).forEach { assertTrue(LaunchTelemetry.isDropped(it), "$it") }
        listOf(401, 403, 429, 500, 503, 0).forEach { assertFalse(LaunchTelemetry.isDropped(it), "$it") }
    }

    // endregion

    // region исходы Android

    @Test fun exitReasonsMapStrictlyByContract() {
        // 4 CRASH, 5 CRASH_NATIVE, 6 ANR, 9 EXCESSIVE_RESOURCE_USAGE, 7 INITIALIZATION_FAILURE
        assertEquals(ExitVerdict("crash", "managed", "CRASH"), LaunchTelemetry.exitVerdict(4))
        assertEquals(ExitVerdict("crash", "native", "CRASH_NATIVE"), LaunchTelemetry.exitVerdict(5))
        assertEquals(ExitVerdict("crash", "fatal", "ANR"), LaunchTelemetry.exitVerdict(6))
        assertEquals(ExitVerdict("crash", "fatal", "EXCESSIVE_RESOURCE_USAGE"), LaunchTelemetry.exitVerdict(9))
        assertEquals(ExitVerdict("crash", "fatal", "INITIALIZATION_FAILURE"), LaunchTelemetry.exitVerdict(7))
        // 1 EXIT_SELF, 10 USER_REQUESTED, 11 USER_STOPPED, 3 LOW_MEMORY, 14 FREEZER, 16 PACKAGE_UPDATED,
        // 15 PACKAGE_STATE_CHANGE, 8 PERMISSION_CHANGE, 12 DEPENDENCY_DIED
        listOf(1, 10, 11, 3, 14, 16, 15, 8, 12).forEach { assertEquals(ExitVerdict("clean"), LaunchTelemetry.exitVerdict(it), "$it") }
        // 0 UNKNOWN, 2 SIGNALED, 13 OTHER и незнакомое значение — без исхода
        listOf(0, 2, 13, 17, 99, -1).forEach { assertNull(LaunchTelemetry.exitVerdict(it), "$it") }
    }

    @Test fun exitReasonsUseTheSameConstantsAsAndroid() {
        assertEquals(android.app.ApplicationExitInfo.REASON_CRASH, 4)
        assertEquals(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, 5)
        assertEquals(android.app.ApplicationExitInfo.REASON_ANR, 6)
        assertEquals(android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, 7)
        assertEquals(android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, 9)
        assertEquals(android.app.ApplicationExitInfo.REASON_EXIT_SELF, 1)
        assertEquals(android.app.ApplicationExitInfo.REASON_LOW_MEMORY, 3)
        assertEquals(android.app.ApplicationExitInfo.REASON_USER_REQUESTED, 10)
        assertEquals(android.app.ApplicationExitInfo.REASON_USER_STOPPED, 11)
        assertEquals(android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED, 12)
        assertEquals(android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE, 8)
    }

    @Test fun exitIsMatchedToThePreviousObservationByTime() {
        val started = now
        val exits = listOf(
            ExitRecord(reason = 5, timestamp = started + 9_000), // позже: чужой
            ExitRecord(reason = 4, timestamp = started + 1_000), // наш — самое раннее после старта
            ExitRecord(reason = 6, timestamp = started - 1), // до старта: от более раннего запуска
        )
        val outcome = assertNotNull(LaunchTelemetry.previousOutcome(null, started, exits, 34))
        assertEquals("crash", outcome.kind)
        assertEquals("managed", outcome.category)
        assertEquals(started + 1_000, outcome.occurredAt)
        assertEquals(sha("v1|android|managed|CRASH|"), outcome.fingerprint)
        assertEquals("clean", LaunchTelemetry.previousOutcome(null, started, listOf(ExitRecord(10, started)), 34)?.kind)
        assertNull(LaunchTelemetry.previousOutcome(null, started, listOf(ExitRecord(4, started - 1)), 34))
        assertNull(LaunchTelemetry.previousOutcome(null, started, listOf(ExitRecord(13, started + 1)), 34))
        assertNull(LaunchTelemetry.previousOutcome(null, started, emptyList(), 34))
    }

    @Test fun beforeApi30ThereIsNoOutcomeEvenWithACrashMarker() {
        val exits = listOf(ExitRecord(10, now + 1))
        assertNull(LaunchTelemetry.previousOutcome(null, now, exits, 29))
        val marker = MarkerOutcome("crash", now + 2, "managed", "c".repeat(64))
        assertNull(LaunchTelemetry.previousOutcome(marker, now, exits, 29))
        assertNull(LaunchTelemetry.previousOutcome(marker, now, emptyList(), 29))
        assertEquals(marker, LaunchTelemetry.previousOutcome(marker, now, exits, 30))
        assertEquals(marker, LaunchTelemetry.previousOutcome(marker, now, exits, 34))
    }

    // endregion

    // region отпечаток

    @Test fun fingerprintFollowsTheContractString() {
        assertEquals(sha("v1|android|managed|java.lang.IllegalStateException|a::b|c::d"),
            LaunchTelemetry.fingerprint("managed", "java.lang.IllegalStateException", listOf("a::b", "c::d")))
        assertEquals(sha("v1|android|native|CRASH_NATIVE|"), LaunchTelemetry.fingerprint("native", "CRASH_NATIVE", emptyList()))
        assertTrue(LaunchTelemetry.isHash(LaunchTelemetry.fingerprint("fatal", "ANR", emptyList())))
    }

    @Test fun fingerprintIgnoresMessageAndLineNumbers() {
        val own = "com.folzy.sonar.player.Queue" to "next"
        val a = LaunchTelemetry.crashOutcome(error("user secret@example.com /sdcard/x", 10, own), now)
        val b = LaunchTelemetry.crashOutcome(error("другое сообщение", 999, own), now + 1000)
        assertEquals(a.fingerprint, b.fingerprint)
        assertEquals(sha("v1|android|managed|java.lang.IllegalStateException|com.folzy.sonar.player.Queue::next"), a.fingerprint)
        assertEquals("managed", a.category)
        val other = LaunchTelemetry.crashOutcome(error("x", 10, "com.folzy.sonar.player.Queue" to "previous"), now)
        assertNotEquals(a.fingerprint, other.fingerprint)
    }

    @Test fun signatureKeepsOnlyOwnFramesUpToFive() {
        val frames = (1..8).flatMap { listOf("com.folzy.sonar.f$it.Cls" to "run$it", "androidx.compose.Foo" to "bar$it") }
        val e = error("m", 1, *frames.toTypedArray())
        val s = LaunchTelemetry.signature(e)
        assertEquals("java.lang.IllegalStateException", s.type)
        assertEquals(5, s.frames.size)
        assertEquals("com.folzy.sonar.f1.Cls::run1", s.frames.first())
        assertTrue(s.frames.all { it.startsWith("com.folzy.sonar.") && "::" in it })
        assertTrue(s.frames.none { it.contains("secret") || it.contains(".kt") || it.any(Char::isWhitespace) })
    }

    @Test fun signatureUsesTheRootCauseAndSurvivesCycles() {
        val root = IllegalArgumentException("inner").also {
            it.stackTrace = arrayOf(StackTraceElement("com.folzy.sonar.A", "m", "A.kt", 1))
        }
        val wrapper = RuntimeException("Unable to start activity", root)
        val s = LaunchTelemetry.signature(wrapper)
        assertEquals("java.lang.IllegalArgumentException", s.type)
        assertEquals(listOf("com.folzy.sonar.A::m"), s.frames)
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertEquals("java.lang.RuntimeException", LaunchTelemetry.signature(a).type)
    }

    @Test fun signatureWithoutOwnFramesHasNoFrames() {
        val s = LaunchTelemetry.signature(error("m", 1, "java.util.ArrayList" to "get"))
        assertTrue(s.frames.isEmpty())
    }

    // endregion
}
