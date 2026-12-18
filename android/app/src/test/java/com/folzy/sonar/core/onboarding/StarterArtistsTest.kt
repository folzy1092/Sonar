package com.folzy.sonar.core.onboarding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class StarterArtistsTest {
    private class Events : StarterEvents {
        val all = mutableMapOf<String, List<String>>()
        override fun read(uid: String) = all[uid].orEmpty()
        override fun write(uid: String, events: List<String>) { all[uid] = events }
    }
    @Test fun offlineRestartDrainsOnlyOriginEventsAndReturnsWinningDecision() = runTest {
        val events = Events()
        val a = StarterSession("u1", "demo1")
        val b = StarterSession("u2", "demo2")
        var identity = a
        var online = false
        val sent = mutableListOf<String>()
        val wire = StarterWire { sess, method, path, body, _ ->
            sent += sess.uid + ":" + method + ":" + path
            when {
                path.endsWith("/service") -> StarterDecision("pending", body!!.jsonObject["source"]!!.jsonPrimitive.content)
                method == "PUT" -> StarterDecision("skipped") // another device won
                else -> StarterDecision("legacy")
            }
        }
        fun new() = StarterArtists(wire, events, this, { identity }, { online })
        val first = new()
        first.changed(a, "sc", true)
        first.changed(a, "sc", true)
        runCurrent()
        assertTrue(sent.isEmpty()); assertEquals(listOf("+sc"),events.read("u1"))
        identity = b; online = true
        val restored = new()
        restored.refresh()
        assertEquals("legacy", restored.state.value?.decision?.status)
        restored.changed(a, "sp", true) // a stale completion from an old connector is ignored
        assertEquals(listOf("+sc"),events.read("u1"))
        identity = a; restored.refresh()
        assertEquals("sc", restored.state.value?.decision?.pendingService); assertTrue(events.read("u1").isEmpty())
        restored.choose(a, listOf(StarterArtist("sca:12","A","sc")))
        assertEquals("skipped", restored.state.value?.decision?.status); assertTrue(restored.selected().isEmpty())
    }
    @Test fun switchedAccountCannotReceiveLateResultOrRemovedArtist() = runTest {
        val barrier = CompletableDeferred<Unit>()
        var session = StarterSession("a", "ta")
        val wire = StarterWire { _, _, _, _, _ ->
            barrier.await()
            StarterDecision("selected", artists=listOf(StarterArtist("yma:9","artist","ym")))
        }
        val store = StarterArtists(wire, Events(), this, {session}, {true})
        val job = launch { store.refresh(session) }
        runCurrent()
        session = StarterSession("b", "tb")
        barrier.complete(Unit); job.join()
        assertTrue(job.isCancelled)
        assertNull(store.state.value); assertTrue(store.selectedRefs().isEmpty())
    }
}
