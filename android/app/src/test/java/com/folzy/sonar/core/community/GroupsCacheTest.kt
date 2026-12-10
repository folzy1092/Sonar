package com.folzy.sonar.core.community

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Зеркало `GroupsCacheTests` (iPhone): файл по аккаунту, битое и чужое не читаем, свежее главнее кэша.
class GroupsCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val payload = """{"chats":[{"id":"public","last":null,"unread":3,"my_read_at":0,"can_write":true}],"muted":false}"""

    @Test
    fun roundTripForSameOwner() {
        val text = assertNotNull(GroupsCache.encode("ann", payload, 5))
        assertEquals(payload, GroupsCache.decode(text, "ann"))
    }

    @Test
    fun otherOwnerOrEmptyOwnerGetsNothing() {
        val text = GroupsCache.encode("ann", payload, 5)!!
        assertNull(GroupsCache.decode(text, "bob"))
        assertNull(GroupsCache.decode(text, ""))
        assertNull(GroupsCache.encode("", payload, 5))
    }

    @Test
    fun brokenFileOrNonChatListIsIgnored() {
        assertNull(GroupsCache.decode("не json", "ann"))
        assertNull(GroupsCache.decode("""{"owner":"ann"}""", "ann"))
        assertNull(GroupsCache.decode(GroupsCache.encode("ann", "[]", 1)!!, "ann"))
    }

    @Test
    fun freshBeatsCacheAndCacheIsStale() {
        val other = """{"chats":[],"muted":true}"""
        val fresh = assertNotNull(GroupsCache.resolve(other, payload))
        assertFalse(fresh.stale)
        assertTrue(fresh.state.muted)
        val cached = assertNotNull(GroupsCache.resolve(null, payload))
        assertTrue(cached.stale)
        assertEquals(3, cached.state.chats.single().unread)
        // свежий не разобрался — кэш
        assertTrue(assertNotNull(GroupsCache.resolve("[]", payload)).stale)
        assertNull(GroupsCache.resolve(null, null))
        assertNull(GroupsCache.resolve("[]", "[]"))
    }

    @Test
    fun fileWriteReadAndClear() {
        val file = File(folder.root, "sub/${GroupsCache.FILE_NAME}")
        val cache = GroupsCache(file)
        assertNull(cache.read("ann"))
        cache.write("ann", payload, 10)
        assertEquals(payload, cache.read("ann"))
        assertNull(cache.read("bob"))
        // перезапись и отсутствие мусора рядом
        cache.write("ann", """{"chats":[],"muted":true}""", 11)
        assertEquals("""{"chats":[],"muted":true}""", cache.read("ann"))
        assertEquals(listOf(GroupsCache.FILE_NAME), file.parentFile!!.list()!!.toList())
        cache.clear()
        assertFalse(file.exists())
        assertNull(cache.read("ann"))
    }

    @Test
    fun emptyOwnerWritesNothing() {
        val file = File(folder.root, GroupsCache.FILE_NAME)
        GroupsCache(file).write("", payload, 1)
        assertFalse(file.exists())
    }
}
