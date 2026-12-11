package com.folzy.sonar.app

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Test

/**
 * Хук «открыть экран комнат» (К3): корень ставит его при запуске, а `RoomLive` — ленивый и при создании ходит на сервер,
 * поэтому хук лежит в `SocialGraph` и комнат не создаёт. Сеть и главный поток — пустышки: планировщик ничего не запускает.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SocialGraphRoomHookTest {
    private fun graph(): SocialGraph {
        val idle = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        return SocialGraph(
            api = { error("сеть не нужна") },
            scope = idle,
            filesDir = File("build/tmp/social-graph-test"),
            hasSession = { false },
            sessionToken = { null },
            username = { null },
            baseUrl = { null },
            syncNow = {},
            startsInForeground = { false },
            log = {},
            music = { error("сервисы не нужны") },
            library = { error("медиатека не нужна") },
            playerQueue = { emptyList() },
            mainScope = idle,
        )
    }

    @Test
    fun `setting the hook does not create rooms`() {
        val graph = graph()

        graph.roomOpenHook = {}

        assertNotNull(graph.roomOpenHook)
        assertFalse(graph.roomsCreated)
    }

    @Test
    fun `hook set before rooms exist is called by the room hook`() {
        val graph = graph()
        var opened = 0
        graph.roomOpenHook = { opened++ }

        val hook = graph.rooms.openHook

        assertTrue(graph.roomsCreated)
        assertNotNull(hook)
        hook()
        assertEquals(1, opened)
    }

    @Test
    fun `hook replaced or cleared after rooms exist is followed`() {
        val graph = graph()
        var first = 0
        var second = 0
        graph.roomOpenHook = { first++ }
        val hook = graph.rooms.openHook!!

        graph.roomOpenHook = { second++ }
        hook()
        graph.roomOpenHook = null
        hook()

        assertEquals(0, first)
        assertEquals(1, second)
    }

    @Test
    fun `clearing a hook that was replaced leaves the new one`() {
        val graph = graph()
        val old: () -> Unit = {}
        val fresh: () -> Unit = {}
        graph.roomOpenHook = old
        graph.roomOpenHook = fresh

        graph.clearRoomOpenHook(old)

        assertTrue(graph.roomOpenHook === fresh)
    }

    @Test
    fun `clearing the current hook removes it`() {
        val graph = graph()
        val hook: () -> Unit = {}
        graph.roomOpenHook = hook

        graph.clearRoomOpenHook(hook)

        assertEquals(null, graph.roomOpenHook)
    }
}
