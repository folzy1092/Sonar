package com.folzy.sonar.playback

import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.DevicePlatform
import java.io.IOException
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class HandoffExchangeTest {
    private val card = HandoffCard("sc:7", "A", "B", 60_000, false)
    private val offer = HandoffOffer("id", card, 120, 60_000)
    private var time = 0L
    private val events = mutableListOf<String>()
    private fun reply(phase: String, ms: Long = 15_000) = HandoffReply(phase, offer.id, card, 452, ms)
    private fun exchange(call: (HandoffRequest) -> HandoffReply) = HandoffExchange(
        { events += it.action; call(it) }, now = { time }, sleep = { time += it },
    )

    private inner class Sender : HandoffSender {
        override val track = card
        var valid = true
        var paused = false
        override fun position() = 450L.takeIf { valid && !paused }
        override fun pause(): Long? {
            if (!valid) return null
            events += "pause"
            paused = true
            return 452L
        }
        override fun stillPaused() = valid && paused
        override fun restore() {
            if (stillPaused()) {
                events += "resume"
                paused = false
            }
        }
    }

    private inner class Receiver : HandoffReceiver {
        var duration = 60_000L
        var audible = false
        var compatible = true
        var decoder = true
        override suspend fun prepare(track: HandoffCard): Long? {
            events += "probe"
            return duration.takeIf { compatible }
        }
        override suspend fun start(position: Long): Boolean {
            assertEquals(452L, position)
            events += "start"
            audible = decoder
            return decoder
        }
        override fun playing() = audible
        override fun silence() {
            events += "silence"
            audible = false
        }
        override fun finish(confirmed: Boolean) {
            events += if (confirmed) "keep" else "rollback"
            audible = confirmed
        }
    }

    @Test fun sourcePausesOnlyForReadyAndChecksStatusAfterLostRelease() = runBlocking {
        val sender = Sender()
        val exchange = exchange {
            when (it.action) {
                "offer" -> reply("offered")
                "status" -> if (sender.paused) reply("playing") else reply("ready")
                "release" -> {
                    assertEquals(card.ref, it.ref)
                    assertEquals(452L, it.position)
                    throw IOException()
                }
                else -> error(it.action)
            }
        }
        assertEquals(HandoffResult.Done, exchange.send("android", sender))
        assertEquals(listOf("offer", "status", "pause", "release", "status"), events)
        assertTrue(sender.paused)
    }

    @Test fun cancelledReceiverRestoresOnlyItsOwnPause() = runBlocking {
        for (changed in listOf(false, true)) {
            val sender = Sender()
            val exchange = exchange {
                when (it.action) {
                    "offer" -> reply("offered")
                    "status" -> reply("ready")
                    "release" -> { sender.valid = !changed; reply("expired") }
                    else -> error(it.action)
                }
            }
            assertEquals(HandoffResult.Cancelled, exchange.send("android", sender))
            assertEquals(changed, sender.paused)
        }
    }

    @Test fun staleInstanceOrNewBlendBeforeReleaseKeepsSourcePlaying() = runBlocking {
        val sender = Sender()
        val exchange = exchange {
            when (it.action) {
                "offer" -> reply("offered")
                "status" -> { sender.valid = false; reply("ready") }
                "cancel" -> reply("cancelled")
                else -> error(it.action)
            }
        }
        assertEquals(HandoffResult.Cancelled, exchange.send("android", sender))
        assertFalse("pause" in events)
        val token = HandoffAnchor.capture(PlaybackState(pos = 1), 5L)
        assertNotEquals(token, token.copy(index = 2))
        assertNotEquals(token, token.copy(epoch = 2))
        assertNotEquals(token, token.copy(owner = 2))
        assertNotEquals(token, token.copy(intent = 6))
    }

    @Test fun detectorRejectsLocalFilesRefReplacementAndExcessDurationBeforeRelease() = runBlocking {
        assertFalse(card.copy(ref = "local:a").valid())
        assertFalse(card.copy(ref = "https://example.org").valid())
        assertTrue(card.compatible(61_000))
        assertFalse(card.compatible(61_001))
        for (receiver in listOf(Receiver().apply { compatible = false }, Receiver().apply { duration = 61_001 })) {
            val exchange = exchange { assertEquals("cancel", it.action); reply("cancelled") }
            assertEquals(HandoffResult.Incompatible, exchange.receive(offer, receiver))
            assertFalse(receiver.audible)
            assertFalse("ready" in events)
        }
    }

    @Test fun acceptedReceiverRequiresRealAudioAndIdempotentStatus() = runBlocking {
        val receiver = Receiver()
        val exchange = exchange {
            when (it.action) {
                "ready" -> { assertEquals(60_000L, it.duration); reply("ready") }
                "status" -> if (receiver.audible) reply("playing") else reply("released")
                "playing" -> throw IOException()
                else -> error(it.action)
            }
        }
        assertEquals(HandoffResult.Done, exchange.receive(offer, receiver))
        assertEquals(listOf("probe", "ready", "status", "start", "playing", "status", "keep"), events)
    }

    @Test fun lateOrDifferentStatusAndFailedDecoderNeverSendPlaying() = runBlocking {
        for (case in 0..2) {
            time = 0
            val receiver = Receiver().apply { decoder = false }
            val exchange = exchange {
                when (it.action) {
                    "ready" -> when (case) {
                        0 -> { time += 100; reply("released", 50) }
                        1 -> reply("released").copy(track = card.copy(ref = "sc:8"))
                        else -> reply("released")
                    }
                    "status" -> reply("expired")
                    "cancel" -> reply("cancelled")
                    else -> error(it.action)
                }
            }
            assertNotEquals(HandoffResult.Done, exchange.receive(offer, receiver))
            assertFalse(receiver.audible)
            assertFalse("playing" in events)
        }
        assertEquals(1, events.count { it == "start" })
    }

    @Test fun uncertainReceiverStopsBeforeLeaseExpires() = runBlocking {
        val receiver = Receiver()
        val exchange = exchange {
            when (it.action) {
                "ready" -> reply("released", 2_000)
                "playing", "status" -> throw IOException()
                "cancel" -> {
                    assertFalse(receiver.audible)
                    assertTrue(time < 2_000)
                    reply("expired")
                }
                else -> error(it.action)
            }
        }
        assertEquals(HandoffResult.Error, exchange.receive(offer, receiver))
        assertTrue("silence" in events)
        assertFalse(receiver.audible)
    }

    @Test fun twoClientsRequireAcceptanceAndNeverPlayTogether() = runBlocking {
        val sender = Sender()
        val receiver = Receiver()
        var phase = "none"
        val link = HandoffExchange(call = { request ->
            check(!receiver.audible || sender.paused)
            when (request.action) {
                "offer" -> phase = "offered"
                "inbox" -> check(phase == "offered")
                "ready" -> {
                    check(!sender.paused && !receiver.audible)
                    phase = "ready"
                }
                "release" -> {
                    check(sender.paused && !receiver.audible && request.position == 452L)
                    phase = "released"
                }
                "playing" -> {
                    check(sender.paused && receiver.audible)
                    phase = "playing"
                }
                "status" -> Unit
                else -> error(request.action)
            }
            reply(phase)
        }, now = { time }, sleep = { time += it; yield() })
        val sending = async { link.send("android", sender) }
        yield()
        val incoming = assertNotNull(link.inbox())
        assertFalse(sender.paused)
        assertFalse(receiver.audible)
        assertTrue(events.isEmpty())
        assertEquals(HandoffResult.Done, link.receive(incoming, receiver))
        assertEquals(HandoffResult.Done, sending.await())
        assertEquals(listOf("probe", "pause", "start", "keep"), events)
    }

    @Test fun wireCarriesOnlyCardAndOtherAppSessions() {
        val request = HandoffRequest("offer", target = "a", track = card, position = 1)
        val json = Json.encodeToJsonElement(HandoffRequest.serializer(), request).jsonObject
        assertEquals(setOf("action", "target", "track", "position_ms"), json.keys)
        assertEquals(setOf("ref", "title", "artist", "duration_ms", "explicit"), json.getValue("track").jsonObject.keys)
        val device = AccountDevice("a", "Phone", DevicePlatform.Android, createdAt = 0, lastSeenAt = 0)
        assertTrue(device.canReceive())
        assertFalse(device.copy(current = true).canReceive())
        assertFalse(device.copy(platform = DevicePlatform.Browser).canReceive())
        assertFalse(device.copy(platform = DevicePlatform.Other).canReceive())
        assertTrue(device.copy(platform = DevicePlatform.Windows).canReceive())
        assertTrue(device.copy(platform = DevicePlatform.Ios).canReceive())
        val mac = Json.decodeFromString(
            AccountDevice.serializer(),
            """{"id":"m1","name":"Mac mini","platform":"macos","current":false}""",
        )
        assertTrue(mac.canReceive())
        assertFalse(mac.copy(current = true).canReceive())
        assertFalse(mac.copy(id = " ").canReceive())
    }
}
