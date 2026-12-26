package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class RoomSeedTest {
    private fun track(ref: String) = Track(ref, "private title", "private artist", url = "file:///local")
    private fun preview(rows: List<Track>, pos: Int, removed: Set<String> = emptySet()): RoomSeedPreview {
        val state = PlaybackState(current = rows.getOrNull(pos), queue = rows, pos = pos, shuffle = true)
        return RoomSeedPreview(RoomSeedOrigin.of(2, RoomGeneration(1, 3), state), state, removed)
    }

    @Test
    fun actualShuffledOrderAndSelectedDuplicateSurviveMultipartTransfer() = runTest {
        for (size in listOf(0, 1, 255, 1000)) {
            val refs = List(size) { i -> if (i == 36 || i == 4) "sc:7" else "ym:${size - i}" }
            val pos = if (size > 36) 36 else 0
            val view = preview(refs.map(::track), pos)
            val seed = view.prepare(view.defaultChoice, 31_000, playing = true, listOf("friend"))
            val parts = mutableListOf<JsonObject>()
            val room = seed.send({ true }, part = {
                parts += it
                it
            }, finish = {
                assertEquals(setOf("request_id", "total", "pos", "position_ms", "playing", "invite"), it.keys)
                assertEquals(JsonPrimitive(seed.requestId), it["request_id"])
                assertEquals(JsonPrimitive(size), it["total"])
                assertEquals(JsonPrimitive(pos), it["pos"])
                assertEquals(JsonPrimitive(if (size == 0) 0 else 31_000), it["position_ms"])
                assertEquals(JsonPrimitive(size > 0), it["playing"])
                assertEquals("friend", it.getValue("invite").jsonArray.single().jsonPrimitive.content)
                RoomCore.newRoom("r", RoomMember("host"), refs, 0)
            })
            assertEquals("r", room?.id)
            assertEquals((size + 99) / 100, parts.size)
            parts.forEachIndexed { index, part ->
                assertEquals(setOf("request_id", "part", "total", "refs"), part.keys)
                assertEquals(JsonPrimitive(seed.requestId), part["request_id"])
                assertEquals(JsonPrimitive(index), part["part"])
                assertEquals(minOf(100, size - index * 100), part.getValue("refs").jsonArray.size)
            }
            assertEquals(refs, parts.flatMap { it.getValue("refs").jsonArray }.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun skippedRowsShiftTheIndexAndAnExcludedCurrentNeverStartsAnotherTrack() {
        val list = listOf(track("file:/private"), track("sc:1"), track("sc:2").copy(available = false),
            track("ym:3"), track("sc:1"), track("yt:id?key=x"), track("sc:4"))
        val view = preview(list, 4, setOf("sc:4"))
        assertEquals(4, view.skipped)
        assertEquals(2, view.pos)
        val all = view.prepare(RoomSeedChoice.All, 31_000, true)
        assertEquals(listOf("sc:1", "ym:3", "sc:1"), all.refs)
        assertEquals(2, all.pos)
        val one = view.prepare(RoomSeedChoice.Current, 31_000, false)
        assertEquals(listOf("sc:1"), one.refs)
        assertFalse(one.playing)
        assertEquals(31_000L, one.positionMs)
        val excluded = preview(list, 2).prepare(RoomSeedChoice.All, 31_000, true)
        assertFalse(excluded.playing)
        assertEquals(0L, excluded.positionMs)
        assertEquals(0, excluded.pos)
        val none = preview(listOf(track("https://host/"), track("local:42")), 0)
        assertEquals(RoomSeedChoice.Empty, none.defaultChoice)
        assertTrue(none.prepare(RoomSeedChoice.Empty, 31_000, true).refs.isEmpty())
        val oversized = preview(List(1001) { track("sp:abc") }, 36)
        assertEquals(1001, oversized.tracks.size)
        assertEquals(RoomSeedChoice.Current, oversized.defaultChoice)
        assertFailsWith<IllegalArgumentException> { oversized.prepare(RoomSeedChoice.All, 0, false) }
    }

    @Test
    fun aMismatchedAckCannotPublish() = runTest {
        val view = preview(listOf(track("sc:1")), 0)
        val seed = view.prepare(RoomSeedChoice.All, 0, false)
        assertFailsWith<ApiError> {
            seed.send({ true }, { JsonObject(emptyMap()) }, { error("unexpected finalization") })
        }
        assertNotEquals(seed.requestId, view.prepare(RoomSeedChoice.All, 0, false).requestId)
    }
}
