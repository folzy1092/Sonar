package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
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
    private val wiring = LiveWiring(onGroup = { groups += it }, onInbox = { inbox += it }, pollOpenChat = { polls += 1 })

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
}
