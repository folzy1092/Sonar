package com.folzy.sonar.core.remote

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

// Связь с ПК: WebSocket поверх TCP к адресу из NSD или из QR. Порт `ios/Sonar/Core/Remote/RemoteConnection.swift`. Только
// текстовые сообщения протокола (`RemoteProtocol`); звук не передаётся.
//
// Сеть и офлайн-режим. Это локальная сеть до ПК, а не сервер и не интернет, поэтому связь идёт МИМО общего клиента `Http.client`
// и его сторожа `OfflineGuard` — как `NWConnection` на iPhone идёт мимо `Net.configuration` (`docs/OFFLINE.md`: «Остаётся
// (локальная сеть): пульт iPhone ↔ ПК»). Офлайн-режим зато проверяют сами пользователи связи: синк по Wi‑Fi и перенос файлов
// (`SyncTarget.choose`, `LANSyncTransport`, `PCFileTransfer` — `OfflineFlag.isOn`). Пульт в офлайне работает.
//
// Потоки: события приходят с потока ввода-вывода по порядку (`Ready`, `Message`…, `Closed` — последним); `send` и `cancel` можно
// звать с любого, в том числе главного: запись идёт в отдельной корутине, закрытие сокета сети не касается.

sealed interface RemoteEvent {
    data object Ready : RemoteEvent

    data class Message(val text: String) : RemoteEvent

    /** Связь закрылась (причина — для журнала). После [RemoteConnection.cancel] события не приходят. */
    data class Closed(val reason: String) : RemoteEvent
}

interface RemoteConnection {
    /** Начать соединение; события — в обработчик, переданный при создании. */
    fun start()

    /** Поставить сообщение в очередь на отправку; после закрытия — ничего. */
    fun send(text: String)

    /** Закрыть самим (выбрали «Этот телефон», ушли со связи) — без события `Closed`. Можно звать повторно. */
    fun cancel()
}

/** Создаёт связь к ПК; в тестах подменяется. [maxMessage] — самое длинное принимаемое сообщение, байт. */
fun interface RemoteConnector {
    fun create(pc: RemotePC, maxMessage: Int, onEvent: (RemoteEvent) -> Unit): RemoteConnection
}

/**
 * Настоящие сокеты. [socketFactory] — чем открывать: по умолчанию обычный; чтобы пульт шёл по Wi‑Fi, даже когда сотовая сеть
 * главнее (у Wi‑Fi нет интернета), приложение может подставить `network.socketFactory` сети Wi‑Fi.
 */
class SocketRemoteConnector(
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val idleTimeoutMs: Int = IDLE_TIMEOUT_MS,
) : RemoteConnector {
    override fun create(pc: RemotePC, maxMessage: Int, onEvent: (RemoteEvent) -> Unit): RemoteConnection =
        SocketRemoteConnection(pc, maxMessage, socketFactory, connectTimeoutMs, idleTimeoutMs, onEvent)

    companion object {
        /** ПК не отвечает (выключен, другой Wi‑Fi) — не ждём бесконечно. */
        const val CONNECT_TIMEOUT_MS = 5_000

        /**
         * Тишина дольше — ПК пропал (сон, Wi‑Fi): сервер ПК сам рвёт связь после 60 с тишины, а пульт пингует раз в 20 с и
         * получает `pong`, так что живая связь молчит не дольше ~20 с.
         */
        const val IDLE_TIMEOUT_MS = 70_000
    }
}

internal class SocketRemoteConnection(
    private val pc: RemotePC,
    private val maxMessage: Int,
    private val socketFactory: SocketFactory,
    private val connectTimeoutMs: Int,
    private val idleTimeoutMs: Int,
    private val onEvent: (RemoteEvent) -> Unit,
) : RemoteConnection {
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var socket: Socket? = null

    override fun start() {
        if (!started.compareAndSet(false, true) || closed.get()) return
        scope.launch { run() }
    }

    override fun send(text: String) {
        if (closed.get()) return
        outgoing.trySend(WebSocketCodec.encode(WebSocketCodec.OP_TEXT, text.toByteArray(Charsets.UTF_8)))
    }

    override fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        release()
    }

    private fun run() {
        try {
            val socket = socketFactory.createSocket().also { this.socket = it }
            if (closed.get()) return release()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(pc.host, pc.port), connectTimeoutMs)
            socket.soTimeout = connectTimeoutMs
            val input = BufferedInputStream(socket.getInputStream())
            val key = WebSocketCodec.newKey()
            socket.getOutputStream().apply {
                write(WebSocketCodec.handshakeRequest(pc.host, pc.port, key))
                flush()
            }
            WebSocketCodec.readHandshakeResponse(input, key)
            socket.soTimeout = idleTimeoutMs
            emit(RemoteEvent.Ready)
            scope.launch { writeLoop(socket) }
            readLoop(DataInputStream(input))
        } catch (error: Exception) {
            finish(error.message ?: error.javaClass.simpleName)
        }
    }

    /** Пишет кадры из очереди по порядку; ошибка записи закрывает связь. Заканчивается, когда очередь закрыта в [release]. */
    private suspend fun writeLoop(socket: Socket) {
        try {
            val out = socket.getOutputStream()
            for (frame in outgoing) {
                out.write(frame)
                out.flush()
            }
        } catch (error: IOException) {
            finish(error.message ?: "write")
        }
    }

    private fun readLoop(input: DataInputStream) {
        var text: ByteArrayOutputStream? = null
        while (!closed.get()) {
            val frame = WebSocketCodec.readFrame(input, maxMessage)
            when (frame.opcode) {
                WebSocketCodec.OP_PING -> queue(WebSocketCodec.encode(WebSocketCodec.OP_PONG, frame.payload))
                WebSocketCodec.OP_PONG -> Unit
                WebSocketCodec.OP_CLOSE -> {
                    queue(WebSocketCodec.encode(WebSocketCodec.OP_CLOSE, frame.payload.take(2).toByteArray()))
                    return finish("closed")
                }
                WebSocketCodec.OP_TEXT -> {
                    text = ByteArrayOutputStream().also { it.write(frame.payload) }
                    if (frame.fin) deliver(text).also { text = null }
                }
                WebSocketCodec.OP_CONTINUATION -> {
                    val buffer = text ?: throw ProtocolException("continuation without start")
                    if (buffer.size() + frame.payload.size > maxMessage) throw ProtocolException("message too big")
                    buffer.write(frame.payload)
                    if (frame.fin) deliver(buffer).also { text = null }
                }
                // двоичные кадры протоколу не нужны
                else -> if (!frame.fin) text = null
            }
        }
    }

    private fun deliver(buffer: ByteArrayOutputStream) = emit(RemoteEvent.Message(buffer.toString(Charsets.UTF_8.name())))

    private fun queue(frame: ByteArray) {
        if (!closed.get()) outgoing.trySend(frame)
    }

    private fun emit(event: RemoteEvent) {
        if (!closed.get()) onEvent(event)
    }

    private fun finish(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        release()
        onEvent(RemoteEvent.Closed(reason))
    }

    private fun release() {
        outgoing.close()
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        scope.cancel()
    }
}
