package com.folzy.sonar.core.remote

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.ProtocolException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Кадры и рукопожатие RFC 6455 — на примерах из самого стандарта.

class WebSocketCodecTest {
    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    @Test
    fun acceptKeyMatchesRfcExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketCodec.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun maskedHelloMatchesRfcExample() {
        val mask = byteArrayOf(0x37, 0xfa.toByte(), 0x21, 0x3d)

        val frame = WebSocketCodec.encode(WebSocketCodec.OP_TEXT, "Hello".toByteArray(), mask)

        assertContentEquals(
            byteArrayOf(0x81.toByte(), 0x85.toByte(), 0x37, 0xfa.toByte(), 0x21, 0x3d, 0x7f, 0x9f.toByte(), 0x4d, 0x51, 0x58),
            frame,
        )
    }

    @Test
    fun framesRoundTripAtEveryLengthForm() {
        for (size in listOf(0, 1, 125, 126, 65_535, 65_536, 200_000)) {
            val payload = ByteArray(size) { (it % 251).toByte() }

            val frame = WebSocketCodec.readFrame(input(WebSocketCodec.encode(WebSocketCodec.OP_TEXT, payload)), maxPayload = 1 shl 20)

            assertTrue(frame.fin)
            assertEquals(WebSocketCodec.OP_TEXT, frame.opcode)
            assertContentEquals(payload, frame.payload, "size=$size")
        }
    }

    @Test
    fun serverFramesAreUnmasked() {
        val frame = WebSocketCodec.readFrame(input(byteArrayOf(0x81.toByte(), 0x05, 'H'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'l'.code.toByte(), 'o'.code.toByte())), 100)

        assertEquals("Hello", frame.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun oversizedFrameIsRefusedBeforeReading() {
        val big = WebSocketCodec.encode(WebSocketCodec.OP_TEXT, ByteArray(1000))

        assertFailsWith<ProtocolException> { WebSocketCodec.readFrame(input(big), maxPayload = 999) }
    }

    @Test
    fun hugeDeclaredLengthIsRefusedWithoutAllocation() {
        // 64-битная длина 2^40: без проверки это был бы `ByteArray(…)` на терабайт
        val bytes = byteArrayOf(0x81.toByte(), 127, 0, 0, 1, 0, 0, 0, 0, 0)

        assertFailsWith<ProtocolException> { WebSocketCodec.readFrame(input(bytes), maxPayload = 1 shl 20) }
    }

    @Test
    fun fragmentedControlFrameIsRefused() {
        assertFailsWith<ProtocolException> { WebSocketCodec.readFrame(input(byteArrayOf(0x09, 0x00)), 100) } // ping без FIN
    }

    @Test
    fun handshakeAcceptsMatchingKeyOnly() {
        val key = "dGhlIHNhbXBsZSBub25jZQ=="
        val good = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nconnection: Upgrade\r\nsec-websocket-accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n"
        WebSocketCodec.readHandshakeResponse(ByteArrayInputStream(good.toByteArray()), key)

        val wrongAccept = good.replace("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", "AAAA")
        assertFailsWith<ProtocolException> { WebSocketCodec.readHandshakeResponse(ByteArrayInputStream(wrongAccept.toByteArray()), key) }
        val notUpgrade = "HTTP/1.1 200 OK\r\n\r\n"
        assertFailsWith<ProtocolException> { WebSocketCodec.readHandshakeResponse(ByteArrayInputStream(notUpgrade.toByteArray()), key) }
        assertFailsWith<IOException> { WebSocketCodec.readHandshakeResponse(ByteArrayInputStream("HTTP/1.1 101".toByteArray()), key) }
    }

    @Test
    fun handshakeRequestBracketsIpv6() {
        val request = WebSocketCodec.handshakeRequest("fe80::1", 53120, "k").toString(Charsets.US_ASCII)

        assertTrue(request.contains("Host: [fe80::1]:53120"))
        assertFalse(WebSocketCodec.handshakeRequest("192.168.1.5", 53120, "k").toString(Charsets.US_ASCII).contains("["))
    }
}
