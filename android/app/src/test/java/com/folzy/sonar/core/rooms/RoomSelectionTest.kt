package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class RoomSelectionTest {
    private val room = RoomCore.newRoom("r", RoomMember("host"),
        listOf("sc:1", "sc:2", "sc:1", "sc:3", "sc:4", "sc:5", "local:7"), 100)
        .copy(members = listOf(RoomMember("host"), RoomMember("guest")))
    private val closed = room.copy(closed = true, rev = 2)
    private val left = room.copy(members = listOf(RoomMember("host")), rev = 2)
    private val cards = room.queue.associate { it.ref to Track(it.ref, "Song", "Singer", url = "ephemeral") }
    private val owner = RoomSelectionOwner("guest", 11, 2, 4, "test")
    private var current: RoomSelectionOwner? = owner
    private var removed = emptySet<String>()
    private var known = emptyList<Track>()
    private var wrote = emptyList<Track>()
    private var writes = 0
    private val selection = RoomSelection({ current }, { removed }, { known }) { stamp, name, tracks ->
        assertEquals(owner, stamp)
        assertEquals("Mix", name)
        writes++
        wrote = tracks
        true
    }

    @Test
    fun onlySeenAvailableUniqueEntriesWithoutAddressesOrMembership() {
        selection.enter(room.id)
        removed = setOf("sc:4")
        val changed = cards.toMutableMap()
        changed["sc:3"] = cards.getValue("sc:3").copy(available = false)
        changed["sc:5"] = cards.getValue("sc:5").copy(title = " ")
        val incoming = closed.copy(queue = listOf(RoomItem("sc:99", "other", "q1")) + closed.queue.drop(2))
        selection.finish(room, incoming, changed + ("sc:99" to Track("sc:99", "New", "A")), false)
        val preview = assertNotNull(selection.preview.value)
        assertEquals(listOf("sc:1"), preview.tracks.map { it.ref })
        assertNull(preview.tracks.single().url)
        assertFalse(preview.changed)
        assertEquals(0, writes)
        assertEquals(RoomSelection.Outcome.Saved, selection.store(preview, "Mix"))
        assertEquals(preview.tracks, wrote)
        assertEquals(RoomSelection.Outcome.Expired, selection.store(preview, "Mix"))
        assertEquals(1, writes)
    }

    @Test
    fun noConsentOnKickWrongRoomOldStateOrPrivacyChange() {
        for (end in listOf(left, closed.copy(id = "other"), closed.copy(rev = room.rev), room.copy(rev = 3))) {
            selection.enter(room.id)
            selection.finish(room, end, cards, false)
            assertNull(selection.preview.value)
        }
        for (next in listOf(null, owner.copy(listening = 6), owner.copy(privacy = 4),
            owner.copy(generation = 12), owner.copy(server = "other"))) {
            current = owner
            selection.enter(room.id)
            current = next
            selection.finish(room, closed, cards, false)
            assertNull(selection.preview.value)
        }
        current = null
        selection.enter(room.id)
        current = owner
        selection.finish(room, closed, cards, false)
        assertNull(selection.preview.value)
        assertEquals(0, writes)
    }

    @Test
    fun explicitExitRechecksAvailabilityThenNeedsAnotherSave() {
        selection.enter(room.id)
        selection.finish(room, left, cards, true)
        val preview = assertNotNull(selection.preview.value)
        removed = setOf("sc:1")
        known = listOf(cards.getValue("sc:2").copy(title = "Renamed"), cards.getValue("sc:3").copy(available = false))
        assertEquals(RoomSelection.Outcome.Changed, selection.store(preview, "Mix"))
        val changed = assertNotNull(selection.preview.value)
        assertTrue(changed.changed)
        assertEquals(listOf("sc:2", "sc:4", "sc:5"), changed.tracks.map { it.ref })
        assertEquals("Renamed", changed.tracks.first().title)
        assertEquals(RoomSelection.Outcome.Expired, selection.store(preview, "Mix"))
        current = null
        assertEquals(RoomSelection.Outcome.Expired, selection.store(changed, "Mix"))
        assertEquals(0, writes)
    }
}
