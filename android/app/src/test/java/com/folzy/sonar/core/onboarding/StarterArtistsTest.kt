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
                path.endsWith("/service") -> { assertEquals(0, body!!.jsonObject["expectedGeneration"]!!.jsonPrimitive.int); StarterDecision("pending", body.jsonObject["source"]!!.jsonPrimitive.content, connectionGeneration=1) }
                method == "PUT" -> { assertEquals(1,body!!.jsonObject["connectionGeneration"]!!.jsonPrimitive.int); StarterDecision("skipped") } // another device won
                else -> StarterDecision("legacy")
            }
        }
        fun new() = StarterArtists(wire, events, this, { identity }, { online })
        val first = new()
        val late = first.begin("sc")
        first.begin("sc")(true)
        late(true)
        runCurrent()
        assertTrue(sent.isEmpty()); assertEquals(listOf("+sc:0"),events.read("u1"))
        identity = b; online = true
        val restored = new()
        restored.refresh()
        assertEquals("legacy", restored.state.value?.decision?.status)
        late(true) // a stale completion from an old connector is ignored
        assertEquals(listOf("+sc:0"),events.read("u1"))
        identity = a; restored.refresh()
        assertEquals("sc", restored.state.value?.decision?.pendingService); assertTrue(events.read("u1").isEmpty())
        restored.choose(a, listOf(StarterArtist("sca:12","A","sc")), 1L)
        assertEquals("skipped", restored.state.value?.decision?.status); assertTrue(restored.selected().isEmpty())
    }
    @Test fun disconnectThenReconnectAndDuplicateCallbacksKeepCausalOrder() = runTest {
        val events = Events()
        val account = StarterSession("u","test")
        val sent = mutableListOf<Pair<Boolean,Long>>()
        var online = false
        val wire = StarterWire { _, _, _, body, _ ->
            val p = body!!.jsonObject
            val v = p["expectedGeneration"]!!.jsonPrimitive.long
            val c = p["connected"]!!.jsonPrimitive.boolean
            sent += c to v
            StarterDecision("pending", if (c) "sc" else null, connectionGeneration=if (c) v+1 else null,
                serviceGenerations=mapOf("sc" to v+1))
        }
        val store = StarterArtists(wire,events,this,{account},{online})
        val late = store.begin("sc")
        store.begin("sc")(false)
        val newLogin = store.begin("sc")
        newLogin(true); late(true); newLogin(true)
        assertEquals(listOf("-sc:0","+sc:1"), events.read("u"))
        runCurrent(); online = true; store.refresh()
        assertEquals(listOf(false to 0L,true to 1L), sent)
        assertEquals(2L,store.state.value?.decision?.connectionGeneration)
    }

    @Test fun conflictIsNeverRetriedAgainstAFreshProviderAccount() = runTest {
        val events = Events()
        val account = StarterSession("u","test")
        var online = false
        var writes = 0
        val wire = StarterWire { _, method, _, _, _ ->
            if (method == "PUT") {
                writes++
                throw com.folzy.sonar.core.account.ApiError(409,"starter_service_changed","stale")
            }
            StarterDecision("pending", "sc", connectionGeneration=3, serviceGenerations=mapOf("sc" to 3))
        }
        val store = StarterArtists(wire,events,this,{account},{online})
        store.begin("sc")(true); store.begin("sc")(false)
        runCurrent(); online = true; store.refresh()
        assertEquals(1,writes); assertTrue(events.read("u").isEmpty())
        assertFailsWith<com.folzy.sonar.core.account.ApiError> {
            store.choose(account,listOf(StarterArtist("sca:2","wrong snapshot","sc")),1)
        }
        assertEquals(2,writes)
        assertEquals(3L,store.state.value?.decision?.connectionGeneration)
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
