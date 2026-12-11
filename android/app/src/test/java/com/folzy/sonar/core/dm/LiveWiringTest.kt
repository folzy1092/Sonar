package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.rooms.RoomEvent
import com.folzy.sonar.core.rooms.RoomWire
import com.folzy.sonar.core.social.InboxItem
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** Связка сокета ЛС с группами и входящими: те же ветки, что `DMStore.handle` на iPhone. */
class LiveWiringTest {
    private val groups = mutableListOf<JsonObject>()
    private val inbox = mutableListOf<InboxItem>()
    private var polls = 0
    private val rooms = mutableListOf<String>()
    private var opened = 0
    private var roomsCreated = true
    private val wiring = LiveWiring(
        onGroup = { groups += it },
        onInbox = { inbox += it },
        pollOpenChat = { polls += 1 },
        onRoom = { rooms += it },
        onOpened = { opened += 1 },
        roomsCreated = { roomsCreated },
    )

    private fun obj(text: String) = SonarJson.parseToJsonElement(text).jsonObject

    @Test
    fun `group event goes to groups whole`() {
        val frame = """{"type":"group.message","message":{"id":"m1","chat_id":"public"}}"""
        wiring.onGroupEvent(obj(frame))
        assertEquals(listOf(obj(frame)), groups)
        assertTrue(inbox.isEmpty())
    }

    @Test
    fun `inbox item is decoded and passed on`() {
        val item = """{"id":"i1","kind":"reaction","from":{"username":"ann","display_name":"Аня"},
            "track":{"ref":"sc:1","title":"T","artist":"A"},"emoji":"🔥","created_at":10,"updated_at":12}"""
        wiring.onInboxItem(obj(item))
        assertEquals(1, inbox.size)
        assertEquals("i1", inbox[0].id)
        assertEquals("Аня", inbox[0].name)
        assertEquals("sc:1", inbox[0].track?.ref)
    }

    @Test
    fun `inbox item of a wrong shape is dropped`() {
        wiring.onInboxItem(obj("""{"id":"i1"}"""))
        wiring.onInboxItem(obj("""{"id":"i2","kind":"reaction","from":"ann","created_at":"x","updated_at":1}"""))
        assertTrue(inbox.isEmpty())
    }

    @Test
    fun `poll step without socket rereads the open group chat`() = runBlocking {
        wiring.onPollWithoutSocket()
        wiring.onPollWithoutSocket()
        assertEquals(2, polls)
    }

    @Test
    fun `friend request and room events go nowhere like on iPhone`() {
        wiring.onOtherEvent("friend.request", obj("""{"type":"friend.request"}"""))
        wiring.onOtherEvent("room.state", obj("""{"type":"room.state"}"""))
        assertTrue(groups.isEmpty() && inbox.isEmpty() && polls == 0)
    }

    @Test
    fun `room events and pong go to rooms as parseable text`() {
        wiring.onOtherEvent("pong", obj("""{"type":"pong","t0":100,"server_ts":150}"""))
        wiring.onOtherEvent("room.error", obj("""{"type":"room.error","room":"r1","code":"full"}"""))
        assertEquals(2, rooms.size)
        assertEquals(RoomEvent.Pong(100, 150), RoomWire.parse(rooms[0]))
        assertEquals(RoomEvent.Error("r1", "full"), RoomWire.parse(rooms[1]))
    }

    @Test
    fun `other events are not sent to rooms`() {
        wiring.onOtherEvent("friend.request", obj("""{"type":"friend.request"}"""))
        wiring.onOtherEvent("hello", obj("""{"type":"hello","server_ts":1}"""))
        assertTrue(rooms.isEmpty())
    }

    @Test
    fun `socket open is passed on`() {
        wiring.onLiveOpen()
        assertEquals(1, opened)
    }

    @Test
    fun `socket open does not bring rooms to life`() {
        roomsCreated = false
        wiring.onLiveOpen()
        assertEquals(0, opened)
    }

    @Test
    fun `room frames and pong are dropped while rooms are not created, invite still gets through`() {
        roomsCreated = false
        wiring.onOtherEvent("pong", obj("""{"type":"pong","t0":100,"server_ts":150}"""))
        wiring.onOtherEvent("room.state", obj("""{"type":"room.state"}"""))
        assertTrue(rooms.isEmpty())
        wiring.onOtherEvent("room.invite", obj("""{"type":"room.invite","room":"r1","from":"ann"}"""))
        assertEquals(1, rooms.size)
    }
}
