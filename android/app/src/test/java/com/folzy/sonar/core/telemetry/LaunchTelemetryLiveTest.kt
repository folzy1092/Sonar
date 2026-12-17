package com.folzy.sonar.core.telemetry

import com.folzy.sonar.core.account.ApiError
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Жизненный цикл статистики запусков: наблюдение, маркер, исход прошлого запуска, очередь на диске, отправка и ack.

@OptIn(ExperimentalCoroutinesApi::class)
class LaunchTelemetryLiveTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val meta = LaunchMetadata("1.0.1", "1442", "release", 15, "android_phone")
    private val queueFile get() = File(dir.root, "telemetry/launches.json")
    private val markerFile get() = File(dir.root, "telemetry/launch-marker.json")

    /** Одно «устройство»: файлы общие между запусками, состояние процесса — у каждого [make] своё. */
    private inner class Env {
        var consent = true
        var signedIn = true
        var offline = false
        var nowMs = 2_000_000_000_000L
        var sdk = 34
        var metadata: LaunchMetadata? = meta
        var exits: List<ExitRecord> = emptyList()
        var failure: Throwable? = null
        val bodies = mutableListOf<LaunchBatch>()

        fun make(): LaunchTelemetryLive = LaunchTelemetryLive(
            queueFile = queueFile, markerFile = markerFile, scope = TestScope(UnconfinedTestDispatcher()),
            consent = { consent }, signedIn = { signedIn }, offline = { offline },
            metadata = { metadata }, exits = { exits }, sdk = sdk,
            send = { body -> bodies.add(body); failure?.let { throw it } },
            now = { nowMs }, newId = { UUID.randomUUID().toString() }, hookCrashes = false,
        )
    }

    private fun kinds(live: LaunchTelemetryLive) = live.snapshot.events.map { it.kind }

    // region сбор

    @Test fun withoutConsentNothingIsCollectedOrWritten() {
        val env = Env().apply { consent = false }
        val live = env.make()
        live.begin()
        assertTrue(live.snapshot.events.isEmpty())
        assertFalse(queueFile.exists())
        assertFalse(markerFile.exists())
        live.recordCrash(IllegalStateException("x"))
        assertFalse(markerFile.exists())
    }

    @Test fun buildWithoutNumberCollectsNothing() {
        val env = Env().apply { metadata = null }
        val live = env.make()
        live.begin()
        assertTrue(live.snapshot.events.isEmpty())
        assertFalse(queueFile.exists())
        assertFalse(markerFile.exists())
    }

    @Test fun beginQueuesStartAndWritesMarkerOnce() {
        val env = Env()
        val live = env.make()
        live.begin()
        live.begin()
        val start = live.snapshot.events.single()
        assertEquals("start", start.kind)
        assertEquals(live.snapshot.active, start)
        assertTrue(queueFile.readText().contains("\"observation_id\":\"${start.observationId}\""))
        val marker = markerFile.readText()
        assertTrue(marker.contains(start.observationId) && marker.contains("\"started_at\":${env.nowMs}"))
        assertFalse(marker.contains("crash"))
    }

    // endregion

    // region исход прошлого запуска

    @Test fun uncaughtExceptionMarkerBecomesACrashOfThePreviousObservation() {
        val env = Env()
        val first = env.make().also { it.begin() }
        val startedId = first.snapshot.events.single().observationId
        env.nowMs += 5_000
        first.recordCrash(IllegalStateException("secret message"))
        env.nowMs += 60_000
        val second = env.make().also { it.begin() }
        val events = second.snapshot.events
        assertEquals(listOf("start", "crash", "start"), events.map { it.kind })
        val crash = events[1]
        assertEquals(startedId, crash.observationId)
        assertEquals("managed", crash.category)
        assertEquals(env.nowMs - 60_000, crash.occurredAt)
        assertNotNull(crash.fingerprint)
        assertFalse(queueFile.readText().contains("secret message"))
        assertTrue(events[2].observationId != startedId)
    }

    @Test fun exitReasonOfThePreviousProcessGivesTheOutcome() {
        val env = Env()
        val first = env.make().also { it.begin() }
        val startedId = first.snapshot.events.single().observationId
        val startedAt = env.nowMs
        env.nowMs += 90_000
        env.exits = listOf(ExitRecord(reason = 5, timestamp = startedAt + 30_000))
        val second = env.make().also { it.begin() }
        val crash = second.snapshot.events.first { it.kind == "crash" }
        assertEquals(startedId, crash.observationId)
        assertEquals("native", crash.category)
        assertEquals(startedAt + 30_000, crash.occurredAt)
    }

    @Test fun cleanExitReasonAndUnknownReason() {
        val env = Env()
        env.make().begin()
        val startedAt = env.nowMs
        env.nowMs += 1_000
        env.exits = listOf(ExitRecord(reason = 10, timestamp = startedAt + 500))
        assertEquals(listOf("start", "clean", "start"), kinds(env.make().also { it.begin() }))
        env.nowMs += 1_000
        env.exits = listOf(ExitRecord(reason = 13, timestamp = env.nowMs - 400))
        assertEquals(listOf("start", "clean", "start", "start"), kinds(env.make().also { it.begin() }))
    }

    @Test fun beforeApi30NoCleanIsEverGuessed() {
        val env = Env().apply { sdk = 29 }
        env.make().begin()
        env.nowMs += 1_000
        env.exits = listOf(ExitRecord(reason = 10, timestamp = env.nowMs - 500))
        assertEquals(listOf("start", "start"), kinds(env.make().also { it.begin() }))
    }

    @Test fun beforeApi30CrashWritesNoMarkerAndGivesNoOutcome() {
        val env = Env().apply { sdk = 29 }
        val first = env.make().also { it.begin() }
        first.recordCrash(IllegalStateException("x"))
        assertTrue(!markerFile.readText().contains("crash"))
        env.nowMs += 1_000
        assertEquals(listOf("start", "start"), kinds(env.make().also { it.begin() }))
    }

    @Test fun outcomeStillWorksAfterTheStartWasAcknowledged() = runTest {
        val env = Env()
        val first = env.make().also { it.begin() }
        first.flush()
        assertTrue(first.snapshot.events.isEmpty())
        env.nowMs += 1_000
        env.exits = listOf(ExitRecord(reason = 6, timestamp = env.nowMs - 500))
        val second = env.make().also { it.begin() }
        assertEquals(listOf("crash", "start"), kinds(second))
        assertEquals("fatal", second.snapshot.events.first().category)
        assertEquals(env.bodies.single().events.single().observationId, second.snapshot.events.first().observationId)
    }

    @Test fun outcomeIsWrittenOnlyForTheObservationOfTheMarker() {
        val env = Env()
        env.make().begin()
        env.nowMs += 1_000
        // маркер подменили чужим наблюдением: исхода у такого нет, а сбой не прилипает к другому запуску
        markerFile.writeText("""{"observation_id":"${UUID.randomUUID()}","started_at":${env.nowMs - 1_000}}""")
        env.exits = listOf(ExitRecord(reason = 4, timestamp = env.nowMs - 500))
        assertEquals(listOf("start", "start"), kinds(env.make().also { it.begin() }))
    }

    @Test fun crashAfterConsentWasWithdrawnIsNotRecorded() {
        val env = Env()
        val live = env.make().also { it.begin() }
        live.wipe()
        assertFalse(markerFile.exists())
        live.recordCrash(IllegalStateException())
        assertFalse(markerFile.exists())
    }

    @Test fun outcomeUsesTheOldBuildOfTheStartEvent() {
        val env = Env()
        env.make().begin()
        env.nowMs += 1_000
        env.metadata = meta.copy(buildId = "1500", appVersion = "1.0.2")
        env.exits = listOf(ExitRecord(reason = 10, timestamp = env.nowMs - 500))
        val events = env.make().also { it.begin() }.snapshot.events
        assertEquals(listOf("1442", "1442", "1500"), events.map { it.buildId })
    }

    // endregion

    // region согласие

    @Test fun withdrawingConsentWipesQueueAndMarker() {
        val env = Env()
        val live = env.make().also { it.begin() }
        assertTrue(queueFile.exists() && markerFile.exists())
        env.consent = false
        live.wipe()
        assertFalse(queueFile.exists())
        assertFalse(markerFile.exists())
        assertTrue(live.snapshot.events.isEmpty())
        assertNull(live.snapshot.active)
    }

    @Test fun oldV1QueueOnDiskIsDiscarded() {
        val env = Env()
        queueFile.parentFile?.mkdirs()
        queueFile.writeText("""{"v":1,"identity":{"build_id":"1442","installation_id":"${UUID.randomUUID()}","created_at":${env.nowMs}},"events":[]}""")
        val live = env.make().also { it.begin() }
        assertEquals(listOf("start"), kinds(live))
        assertFalse(queueFile.readText().contains("installation_id"))
    }

    // endregion

    // region отправка

    @Test fun sendsOnlyWithConsentSignInAndOnline() = runTest {
        val env = Env()
        val live = env.make().also { it.begin() }
        env.consent = false
        live.flush()
        env.consent = true
        env.signedIn = false
        live.flush()
        env.signedIn = true
        env.offline = true
        live.flush()
        assertTrue(env.bodies.isEmpty())
        assertEquals(1, live.snapshot.events.size)
        env.offline = false
        live.flush()
        assertEquals(1, env.bodies.size)
        assertEquals(2, env.bodies.single().v)
    }

    @Test fun beforeBeginNothingIsSent() = runTest {
        val env = Env()
        env.make().flush()
        assertTrue(env.bodies.isEmpty())
    }

    @Test fun acceptedBatchIsRemovedAndSavedButOpenObservationStays() = runTest {
        val env = Env()
        val live = env.make().also { it.begin() }
        live.flush()
        assertTrue(live.snapshot.events.isEmpty())
        assertNotNull(live.snapshot.active)
        val saved = LaunchTelemetry.restore(queueFile.readText(), true, env.nowMs)
        assertTrue(saved.events.isEmpty())
        assertNotNull(saved.active)
    }

    @Test fun batchesAreFiftyEventsEach() = runTest {
        val env = Env()
        // очередь вмещает 100 событий: 99 старых наблюдений на диске и свой старт при запуске
        val old = (1..99).map {
            LaunchTelemetry.startEvent(meta, UUID.randomUUID().toString(), UUID.randomUUID().toString(), env.nowMs - it)
        }
        queueFile.parentFile?.mkdirs()
        queueFile.writeText(LaunchTelemetry.encode(LaunchQueue(events = old)))
        val live = env.make().also { it.begin() }
        assertEquals(100, live.snapshot.events.size)
        live.flush()
        assertEquals(listOf(50, 50), env.bodies.map { it.events.size })
        assertTrue(live.snapshot.events.isEmpty())
    }

    @Test fun serverAnswersThatDropTheBatch() = runTest {
        for (status in listOf(400, 413, 422)) {
            val env = Env().apply { failure = ApiError(status, "x", "x") }
            val live = env.make().also { it.begin() }
            live.flush()
            assertEquals(1, env.bodies.size, "$status")
            assertTrue(live.snapshot.events.isEmpty(), "$status снимает пачку")
            queueFile.delete()
            markerFile.delete()
        }
    }

    @Test fun serverAnswersThatKeepTheBatch() = runTest {
        val failures = listOf(
            ApiError(429, "too_many", "x"), ApiError(500, "http_500", "x"), ApiError(503, "x", "x"),
            ApiError(401, "unauthorized", "x"), ApiError.network("сбой сети"),
        )
        for (failure in failures) {
            val env = Env().apply { this.failure = failure }
            val live = env.make().also { it.begin() }
            assertFailsWithApiError { live.flush() }
            assertEquals(1, live.snapshot.events.size, "${failure.status} оставляет событие")
            assertTrue(queueFile.readText().contains("\"kind\":\"start\""))
            queueFile.delete()
            markerFile.delete()
        }
    }

    private suspend fun assertFailsWithApiError(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: ApiError) {
            return
        }
        throw AssertionError("ожидалась ошибка запроса")
    }

    @Test fun sendsNoMoreThanOncePerHour() = runTest {
        val env = Env().apply { failure = ApiError(500, "x", "x") }
        val live = env.make().also { it.begin() }
        assertFailsWithApiError { live.flush() }
        live.flush()
        assertEquals(1, env.bodies.size)
        env.nowMs += LaunchTelemetryLive.HOUR_MS - 1
        live.flush()
        assertEquals(1, env.bodies.size)
        env.nowMs += 1
        assertFailsWithApiError { live.flush() }
        assertEquals(2, env.bodies.size)
    }

    @Test fun consentWithdrawnDuringTheRequestKeepsTheWipe() = runTest {
        val env = Env()
        lateinit var live: LaunchTelemetryLive
        live = LaunchTelemetryLive(
            queueFile = queueFile, markerFile = markerFile, scope = TestScope(UnconfinedTestDispatcher()),
            consent = { env.consent }, signedIn = { true }, offline = { false }, metadata = { meta }, exits = { emptyList() },
            sdk = 34, send = { env.consent = false; live.wipe() }, now = { env.nowMs }, hookCrashes = false,
        )
        live.begin()
        live.flush()
        assertFalse(queueFile.exists())
        assertFalse(markerFile.exists())
        assertTrue(live.snapshot.events.isEmpty())
    }

    // endregion
}
