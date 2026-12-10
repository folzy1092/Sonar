package com.folzy.sonar.core.remote

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

// Минимальный WebSocket-клиент (RFC 6455) — только то, что нужно пульту: рукопожатие `ws://`, текстовые кадры с маской,
// ping / pong / close, фрагменты. Свой, а не OkHttp, потому что Android с targetSdk 28+ не даёт OkHttp ходить по `ws://` без
// `cleartextTrafficPermitted`, а адреса домашней сети в `network_security_config` не перечислить (только домены, не диапазоны
// IP) — пришлось бы разрешить открытый HTTP всему приложению. Обычный `java.net.Socket` этой политике не подчиняется.
// Чистые функции без сети: сокет и потоки — `RemoteConnection.kt`. ПК — `tokio-tungstenite` (`remote/server.rs`).

internal object WebSocketCodec {
    const val OP_CONTINUATION = 0
    const val OP_TEXT = 1
    const val OP_CLOSE = 8
    const val OP_PING = 9
    const val OP_PONG = 10

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val KEY_BYTES = 16
    private const val MAX_HEADER_BYTES = 8 * 1024
    private const val MAX_CONTROL_PAYLOAD = 125
    private const val LEN_16 = 126
    private const val LEN_64 = 127
    private val random = SecureRandom()

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    fun newKey(): String = Base64.getEncoder().encodeToString(ByteArray(KEY_BYTES).also(random::nextBytes))

    /** `Sec-WebSocket-Accept`, который обязан вернуть сервер на наш ключ. */
    fun acceptKey(key: String): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII)))

    fun handshakeRequest(host: String, port: Int, key: String): ByteArray {
        val authority = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        return (
            "GET / HTTP/1.1\r\nHost: $authority\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
    }

    /** Читает ответ сервера до пустой строки (не заходя в кадры) и проверяет «101» и `Sec-WebSocket-Accept`. */
    fun readHandshakeResponse(input: InputStream, key: String) {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) throw EOFException("handshake")
            head.append(b.toChar())
            if (head.length > MAX_HEADER_BYTES) throw ProtocolException("handshake too long")
        }
        val lines = head.toString().split("\r\n")
        if (!lines.first().split(' ').getOrNull(1).equals("101")) throw ProtocolException("handshake: ${lines.first().take(40)}")
        val accept = lines.drop(1).firstNotNullOfOrNull { line ->
            line.substringBefore(':', "").takeIf { it.equals("Sec-WebSocket-Accept", ignoreCase = true) }?.let { line.substringAfter(':').trim() }
        }
        if (accept != acceptKey(key)) throw ProtocolException("handshake: bad accept")
    }

    /** Кадр клиента: всегда с маской (RFC 6455 §5.3). */
    fun encode(opcode: Int, payload: ByteArray, mask: ByteArray = ByteArray(4).also(random::nextBytes)): ByteArray {
        val size = payload.size
        val head = java.io.ByteArrayOutputStream(size + 14)
        head.write(0x80 or opcode)
        when {
            size < LEN_16 -> head.write(0x80 or size)
            size <= 0xFFFF -> {
                head.write(0x80 or LEN_16)
                head.write(size ushr 8)
                head.write(size)
            }
            else -> {
                head.write(0x80 or LEN_64)
                for (shift in 56 downTo 0 step 8) head.write((size.toLong() ushr shift).toInt() and 0xFF)
            }
        }
        head.write(mask)
        val body = ByteArray(size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        head.write(body)
        return head.toByteArray()
    }

    /** Один кадр сервера. Длиннее [maxPayload] или нарушение протокола — [IOException]. */
    fun readFrame(input: DataInputStream, maxPayload: Int): Frame {
        val first = input.readUnsignedByte()
        val second = input.readUnsignedByte()
        val fin = first and 0x80 != 0
        val opcode = first and 0x0F
        val masked = second and 0x80 != 0
        val length = when (val short = second and 0x7F) {
            LEN_16 -> input.readUnsignedShort().toLong()
            LEN_64 -> input.readLong()
            else -> short.toLong()
        }
        val isControl = opcode >= OP_CLOSE
        if (length < 0 || length > maxPayload) throw ProtocolException("frame too big")
        if (isControl && (!fin || length > MAX_CONTROL_PAYLOAD)) throw ProtocolException("bad control frame")
        val mask = if (masked) ByteArray(4).also(input::readFully) else null
        val payload = ByteArray(length.toInt()).also(input::readFully)
        if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return Frame(fin, opcode, payload)
    }
}
