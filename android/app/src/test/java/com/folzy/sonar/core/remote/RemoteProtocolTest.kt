package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.playback.RepeatMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import org.junit.Test

// Протокол пульта (docs/API.md «Пульт»): те же примеры, что в `ios/SonarTests/RemoteTests.swift` и в тестах
// `windows/src-tauri/src/remote/protocol.rs` — Android обязан говорить с ПК теми же сообщениями, что iPhone.

class RemoteProtocolTest {
    private fun envelope(text: String) = SonarJson.parseToJsonElement(text) as JsonObject

    private fun body(text: String) = envelope(text)["body"] as? JsonObject ?: JsonObject(emptyMap())

    // MARK: - Телефон → ПК

    @Test
    fun helloEnvelope() {
        val text = RemoteOutgoing.Hello(testPhone, TEST_KEY).encoded("i1")

        val root = envelope(text)
        assertEquals(RemoteProtocol.VERSION, (root["v"] as JsonPrimitive).int)
        assertEquals("hello", (root["type"] as JsonPrimitive).content)
        assertEquals("i1", (root["id"] as JsonPrimitive).content)
        assertNull(root["re"])
        assertEquals(TEST_KEY, (body(text)["key"] as JsonPrimitive).content)
        val device = body(text)["device"] as JsonObject
        assertEquals(testPhone.id, (device["id"] as JsonPrimitive).content)
        assertEquals("iPhone 16", (device["name"] as JsonPrimitive).content)
    }

    @Test
    fun pairCleansDeviceName() {
        val text = RemoteOutgoing.Pairing(RemoteDevice("x", "  Мой\u0007 iPhone \n"), "123456").encoded("i2")

        assertEquals("pair", (envelope(text)["type"] as JsonPrimitive).content)
        assertEquals("123456", (body(text)["code"] as JsonPrimitive).content)
        assertEquals("Мой iPhone", ((body(text)["device"] as JsonObject)["name"] as JsonPrimitive).content)
    }

    @Test
    fun pingHasNoBody() {
        val root = envelope(RemoteOutgoing.Ping.encoded("i3"))

        assertEquals("ping", (root["type"] as JsonPrimitive).content)
        assertNull(root["body"])
    }

    @Test
    fun encodingIsStable() {
        assertEquals("""{"id":"i4","type":"next","v":1}""", RemoteOutgoing.Command(RemoteCommand.Next).encoded("i4"))
        assertEquals(
            """{"body":{"ms":61000},"id":"i5","type":"seek","v":1}""",
            RemoteOutgoing.Command(RemoteCommand.Seek(61000)).encoded("i5"),
        )
    }

    @Test
    fun commandTypes() {
        assertEquals("toggle", RemoteCommand.Toggle.type)
        assertEquals("prev", RemoteCommand.Prev.type)
        assertEquals("volume", RemoteCommand.Volume(0.5).type)
        assertEquals("like", RemoteCommand.Like().type)
        assertEquals("play", RemoteCommand.PlayWave.type)
        assertEquals("play", RemoteCommand.Play("sc:1").type)
        assertEquals("queue_add", RemoteCommand.QueueAdd("sc:1", null, true).type)
        assertEquals("queue_play_index", RemoteCommand.QueuePlayIndex(2).type)
    }

    @Test
    fun commandBodiesClampValues() {
        assertEquals(0, (RemoteCommand.Seek(-5).body["ms"] as JsonPrimitive).int)
        assertEquals(1.0, (RemoteCommand.Volume(1.7).body["value"] as JsonPrimitive).double)
        assertEquals(0.0, (RemoteCommand.Volume(-0.2).body["value"] as JsonPrimitive).double)
        assertEquals(0.0, (RemoteCommand.Volume(Double.NaN).body["value"] as JsonPrimitive).double)
        assertTrue(RemoteCommand.Toggle.body.isEmpty())
        assertEquals(3, (RemoteCommand.QueuePlayIndex(3).body["index"] as JsonPrimitive).int)
    }

    @Test
    fun likeBodyOnlyHasGivenFields() {
        assertTrue(RemoteCommand.Like().body.isEmpty())

        val body = RemoteCommand.Like("ym:5", false).body

        assertEquals("ym:5", (body["ref"] as JsonPrimitive).content)
        assertFalse((body["value"] as JsonPrimitive).boolean)
    }

    @Test
    fun playCarriesTrackOnlyForSameRef() {
        val one = track("sc:42")

        val play = RemoteCommand.Play("sc:42", one).body

        assertFalse((play["wave"] as JsonPrimitive).boolean)
        assertEquals("sc:42", (play["ref"] as JsonPrimitive).content)
        val sent = play["track"] as JsonObject
        assertEquals("sc:42", (sent["ref"] as JsonPrimitive).content)
        assertEquals(200_000, (sent["duration_ms"] as JsonPrimitive).int)
        assertNull(RemoteCommand.Play("sc:1", one).body["track"], "чужой трек не прикладываем")
        val add = RemoteCommand.QueueAdd("sc:42", one, next = true).body
        assertTrue((add["next"] as JsonPrimitive).boolean)
        assertNotNull(add["track"])
        assertTrue((RemoteCommand.PlayWave.body["wave"] as JsonPrimitive).boolean)
    }

    @Test
    fun keyNeverReachesToString() {
        assertFalse(RemoteOutgoing.Hello(testPhone, TEST_KEY).toString().contains(TEST_KEY))
        assertFalse(RemoteIncoming.Paired(RemotePCInfo("pc-1", "PC"), TEST_KEY).toString().contains(TEST_KEY))
    }

    // MARK: - ПК → телефон

    @Test
    fun decodeWelcome() {
        val decoded = RemoteProtocol.decode("""{"v":1,"type":"welcome","re":"i1","body":{"pc":{"id":"pc-1","name":"Folzy-PC"}}}""")

        assertEquals("i1", decoded.re)
        assertEquals(RemoteIncoming.Welcome(RemotePCInfo("pc-1", "Folzy-PC")), decoded.message)
    }

    @Test
    fun decodePaired() {
        val text = """{"v":1,"type":"paired","body":{"pc":{"id":"pc-1","name":"PC"},"key":"$TEST_KEY"}}"""

        assertEquals(RemoteIncoming.Paired(RemotePCInfo("pc-1", "PC"), TEST_KEY), RemoteProtocol.decode(text).message)
    }

    @Test
    fun decodePairedRejectsBadKey() {
        val error = assertFailsWith<RemoteDecodeError.BadBody> {
            RemoteProtocol.decode("""{"v":1,"type":"paired","body":{"pc":{"id":"pc-1"},"key":"short"}}""")
        }
        assertEquals("key", error.what)
    }

    @Test
    fun decodeWelcomeNeedsPC() {
        val error = assertFailsWith<RemoteDecodeError.BadBody> { RemoteProtocol.decode("""{"v":1,"type":"welcome","body":{}}""") }
        assertEquals("pc", error.what)
    }

    @Test
    fun decodeState() {
        val text = """
        {"v":1,"type":"state","body":{
          "track":{"ref":"sc:1","title":"Song","artist":"A","artists":[],"duration_ms":180000,"explicit":false,"available":true},
          "position_ms":30000,"duration_ms":180000,"playing":true,"volume":0.4,"repeat":"one","shuffle":true,
          "liked":true,"queue":[],"context_title":"Любимые","device":{"id":"pc-1","name":"PC","kind":"desktop"}}}
        """
        val state = assertIs<RemoteIncoming.State>(RemoteProtocol.decode(text).message).state

        assertEquals("sc:1", state.track?.ref)
        assertEquals(30000, state.positionMs)
        assertEquals(180_000, state.durationMs)
        assertTrue(state.playing)
        assertEquals(0.4, state.volume)
        assertEquals(RepeatMode.One, state.repeatMode)
        assertTrue(state.shuffle)
        assertTrue(state.liked)
        assertEquals("Любимые", state.contextTitle)
        assertEquals(RemoteState.Device("pc-1", "PC", "desktop"), state.device)
        assertEquals(180.0, state.duration)
    }

    @Test
    fun stateIsTolerant() {
        val text = """
        {"v":1,"type":"state","body":{"position_ms":-5,"duration_ms":1e15,"volume":7,"repeat":"forever",
          "queue":[{"ref":"sc:2","title":"Ok","artist":"B","artists":[],"duration_ms":1,"explicit":false,"available":true},
                   {"broken":true}],
          "future_field":42}}
        """
        val state = assertIs<RemoteIncoming.State>(RemoteProtocol.decode(text).message).state

        assertNull(state.track)
        assertEquals(0, state.positionMs)
        assertEquals(24 * 60 * 60 * 1000, state.durationMs)
        assertEquals(1.0, state.volume)
        assertEquals(RepeatMode.Off, state.repeatMode)
        assertFalse(state.playing)
        assertEquals(listOf("sc:2"), state.queue.map { it.ref })
    }

    @Test
    fun stateQueueIsLimited() {
        val one = """{"ref":"sc:1","title":"T","artist":"A","artists":[],"duration_ms":1,"explicit":false,"available":true}"""
        val queue = List(70) { one }.joinToString(",")

        val state = assertIs<RemoteIncoming.State>(RemoteProtocol.decode("""{"v":1,"type":"state","body":{"queue":[$queue]}}""").message).state

        assertEquals(RemoteProtocol.QUEUE_LIMIT, state.queue.size)
    }

    @Test
    fun decodeErrorPongBye() {
        assertEquals(RemoteIncoming.Error("bad_code"), RemoteProtocol.decode("""{"v":1,"type":"error","re":"i2","body":{"code":"bad_code"}}""").message)
        assertEquals(RemoteIncoming.Error("unknown"), RemoteProtocol.decode("""{"v":1,"type":"error"}""").message)
        assertEquals(RemoteIncoming.Pong, RemoteProtocol.decode("""{"v":1,"type":"pong","re":"i9"}""").message)
        assertEquals(RemoteIncoming.Bye("unpaired"), RemoteProtocol.decode("""{"v":1,"type":"bye","body":{"reason":"unpaired"}}""").message)
    }

    @Test
    fun emptyReIsNull() {
        assertNull(RemoteProtocol.decode("""{"v":1,"type":"pong","re":""}""").re)
    }

    @Test
    fun decodeRejectsBadInput() {
        assertEquals(RemoteDecodeError.BadJson, assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("not json") })
        assertEquals(RemoteDecodeError.BadJson, assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("[1,2]") })
        assertEquals(RemoteDecodeError.BadJson, assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("""{"v":1}""") })
        assertEquals(RemoteDecodeError.BadVersion(2), assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("""{"v":2,"type":"pong"}""") })
        assertEquals(RemoteDecodeError.BadVersion(-1), assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("""{"type":"pong"}""") })
        assertEquals(RemoteDecodeError.Unknown("dance"), assertFailsWith<RemoteDecodeError> { RemoteProtocol.decode("""{"v":1,"type":"dance"}""") })
    }

    // MARK: - Позиция

    @Test
    fun positionMovesOnlyWhilePlaying() {
        val playing = RemoteState(positionMs = 10_000, durationMs = 60_000, playing = true)
        assertEquals(15.0, playing.position(5.0), 0.001)
        assertEquals(60.0, playing.position(500.0), 0.001)
        assertEquals(10.0, playing.position(-3.0), 0.001)
        val paused = RemoteState(positionMs = 10_000, durationMs = 60_000, playing = false)
        assertEquals(10.0, paused.position(5.0), 0.001)
        // длительность неизвестна — не упираемся
        val stream = RemoteState(positionMs = 1000, durationMs = 0, playing = true)
        assertEquals(3.0, stream.position(2.0), 0.001)
    }

    // MARK: - Код, ключ, имя

    @Test
    fun codeChecks() {
        assertTrue(RemoteProtocol.isCode("012345"))
        assertFalse(RemoteProtocol.isCode("12345"))
        assertFalse(RemoteProtocol.isCode("1234567"))
        assertFalse(RemoteProtocol.isCode("12a456"))
        assertFalse(RemoteProtocol.isCode("١٢٣٤٥٦"))
        assertEquals("123456", RemoteProtocol.cleanCode(" 123-456 "))
        assertEquals("123456", RemoteProtocol.cleanCode("12 34 56 78"))
        assertEquals("", RemoteProtocol.cleanCode("abc"))
    }

    @Test
    fun keyAndDeviceIdChecks() {
        assertTrue(RemoteProtocol.isKey(TEST_KEY))
        assertTrue(RemoteProtocol.isKey("AbC-_0123456789xyz"))
        assertFalse(RemoteProtocol.isKey("short"))
        assertFalse(RemoteProtocol.isKey("a".repeat(129)))
        assertFalse(RemoteProtocol.isKey("aaaaaaaaaaaaaaaa+/"))
        assertTrue(RemoteProtocol.isDeviceId(java.util.UUID.randomUUID().toString().lowercase()))
        assertFalse(RemoteProtocol.isDeviceId(""))
        assertFalse(RemoteProtocol.isDeviceId("a b"))
        assertFalse(RemoteProtocol.isDeviceId("a".repeat(65)))
    }

    @Test
    fun cleanName() {
        assertEquals("iPhone", RemoteProtocol.cleanName("  iPhone\t"))
        assertEquals("iPhone", RemoteProtocol.cleanName("\u0000\n"))
        assertEquals(RemoteProtocol.MAX_DEVICE_NAME, RemoteProtocol.cleanName("я".repeat(100)).length)
    }

    @Test
    fun errorTextsCoverCodes() {
        val fallback = RemoteErrorText.russian("whatever")
        for (code in listOf("bad_code", "code_expired", "no_code", "code_burned", "not_paired", "bad_version")) {
            assertNotEquals(fallback, RemoteErrorText.russian(code), code)
        }
    }
}
