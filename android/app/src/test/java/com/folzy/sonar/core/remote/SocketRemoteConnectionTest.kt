package com.folzy.sonar.core.remote

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Before
import org.junit.Test

// Настоящий сокет против настоящего WebSocket-сервера (MockWebServer): рукопожатие, текст в обе стороны, закрытие, отмена.

class SocketRemoteConnectionTest {
    private val server = MockWebServer()
    private val received = LinkedBlockingQueue<String>()
    private val events = LinkedBlockingQueue<RemoteEvent>()

    @Volatile
    private var serverSocket: WebSocket? = null

    @Before
    fun setUp() {
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket = webSocket
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.add(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }).build(),
        )
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun connect(maxMessage: Int = RemoteProtocol.MAX_MESSAGE): RemoteConnection {
        val pc = RemotePC("pc", "PC", server.hostName, server.port)
        return SocketRemoteConnector().create(pc, maxMessage) { events.add(it) }.also { it.start() }
    }

    /** Серверный конец: `onOpen` может отстать от ответа клиенту на пару мс. */
    private fun peer(): WebSocket {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) serverSocket?.let { return it }.also { Thread.sleep(5) }
        error("сервер не открыл сокет")
    }

    private fun next(): RemoteEvent = events.poll(5, TimeUnit.SECONDS) ?: error("событие не пришло")

    @Test
    fun readyThenTextBothWays() {
        val connection = connect()

        assertEquals(RemoteEvent.Ready, next())
        connection.send("""{"v":1,"type":"ping","id":"i1"}""")
        assertEquals("""{"v":1,"type":"ping","id":"i1"}""", received.poll(5, TimeUnit.SECONDS))
        peer().send("""{"v":1,"type":"pong"}""")
        assertEquals(RemoteEvent.Message("""{"v":1,"type":"pong"}"""), next())
        connection.cancel()
    }

    @Test
    fun cyrillicAndLongMessagesSurvive() {
        val connection = connect(maxMessage = 300_000)
        assertEquals(RemoteEvent.Ready, next())
        val text = "Привет, ПК! ".repeat(10_000) // ~200 КБ: длинная форма длины кадра

        connection.send(text)
        assertEquals(text, received.poll(5, TimeUnit.SECONDS))
        peer().send(text)

        assertEquals(RemoteEvent.Message(text), next())
        connection.cancel()
    }

    @Test
    fun messagesComeInOrder() {
        val connection = connect()
        next()

        connection.send("a")
        connection.send("b")
        connection.send("c")

        assertEquals(listOf("a", "b", "c"), List(3) { received.poll(5, TimeUnit.SECONDS) })
        connection.cancel()
    }

    @Test
    fun serverCloseGivesClosedLast() {
        val connection = connect()
        next()

        peer().close(1000, "bye")

        assertIs<RemoteEvent.Closed>(next())
        connection.cancel()
    }

    @Test
    fun cancelStopsEventsAndSends() {
        val connection = connect()
        next()

        connection.cancel()
        connection.cancel() // повторно — безопасно
        connection.send("late")

        assertNull(events.poll(300, TimeUnit.MILLISECONDS), "после cancel событий нет")
        assertNull(received.poll(300, TimeUnit.MILLISECONDS), "после cancel ничего не уходит")
    }

    @Test
    fun oversizedServerMessageClosesConnection() {
        val connection = connect(maxMessage = 1000)
        next()

        peer().send("x".repeat(5000))

        val closed = assertIs<RemoteEvent.Closed>(next())
        assertTrue(closed.reason.isNotEmpty())
        connection.cancel()
    }

    @Test
    fun refusedConnectionGivesClosed() {
        val port = server.port
        server.close()
        val pc = RemotePC("pc", "PC", "127.0.0.1", port)

        SocketRemoteConnector(connectTimeoutMs = 1000).create(pc, 1000) { events.add(it) }.start()

        assertIs<RemoteEvent.Closed>(next())
    }
}
