package com.folzy.sonar.core.library

import com.folzy.sonar.core.library.LibraryFolders.Item
import com.folzy.sonar.core.sync.FolderStore
import com.folzy.sonar.core.sync.FolderSync
import com.folzy.sonar.core.sync.SyncAdapter
import com.folzy.sonar.core.sync.SyncChange
import com.folzy.sonar.core.sync.SyncJournal
import com.folzy.sonar.core.sync.SyncJournalView
import com.folzy.sonar.core.sync.SyncKey
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LibraryFoldersTest {
    private val a = "aaaaaaaa-0000-0000-0000-000000000000"
    private val b = "bbbbbbbb-0000-0000-0000-000000000000"
    private val c = "cccccccc-0000-0000-0000-000000000000"
    private val n = LibraryFolders.NAME
    private val p = LibraryFolders.PARENT
    private val entry = LibraryFolders.PLAYLIST + "list:12"
    private val names = mapOf(n + a to "A", n + b to "B", n + c to "C")

    @Test fun pendingNamesAndMergedCyclesAreReadOnlyAndOrderIndependent() {
        val raw = names + mapOf(p + b to a, p + c to b, p + a to c, entry to c)
        repeat(20) {
            val shuffled = raw.entries.shuffled().associate { it.toPair() }
            val tree = LibraryFolders(shuffled)
            assertEquals(raw, tree.rows)
            assertEquals(mapOf(b to a, c to b), tree.parents)
            assertEquals(listOf(a), tree.children(null))
            assertEquals(c, tree.playlists["list:12"])
            assertFalse(tree.canMove(Item(a, true), c))
            assertNull(tree.move(Item(b, true), b))
        }
        val missing = LibraryFolders(raw - (n + c))
        assertNull(missing.playlists["list:12"])
        assertNull(missing.parents[a])
    }

    @Test fun removeUndoRetainsConcurrentPlaylistMoveAndRenameDoesNotInvalidateMove() {
        val tree = LibraryFolders(names + mapOf(p + b to a, entry to a))
        val remove = checkNotNull(tree.remove(a))
        val missing = LibraryFolders(checkNotNull(tree.applying(remove)))
        assertNull(missing.parents[b])
        assertNull(missing.playlists["list:12"])
        val moved = checkNotNull(missing.move(Item("list:12", false), c))
        val next = LibraryFolders(checkNotNull(missing.applying(moved)))
        val again = LibraryFolders(checkNotNull(next.applying(remove.undo())))
        assertEquals(a, again.parents[b])
        assertEquals(c, again.playlists["list:12"])
        val rename = checkNotNull(again.rename(c, " Другой "))
        val renamed = LibraryFolders(checkNotNull(again.applying(rename)))
        assertEquals("Другой", renamed.names[c])
        assertEquals(a, checkNotNull(renamed.applying(moved.undo()))[entry])
        assertNull(LibraryFolders(again.rows + (entry to b)).applying(moved.undo()))
    }

    @Test fun staleTargetOrNewCycleCannotCommitAndNamesCountCodePoints() {
        val tree = LibraryFolders(names)
        val move = checkNotNull(tree.move(Item(a, true), b))
        assertNull(LibraryFolders(names - (n + b)).applying(move))
        assertNull(LibraryFolders(names + (p + b to a)).applying(move))
        assertTrue(LibraryFolders.valid(n + a, "𝄞".repeat(120)))
        assertFalse(LibraryFolders.valid(n + a, "𝄞".repeat(121)))
        assertFalse(LibraryFolders.valid(n + a, "x\ny"))
        assertFalse(LibraryFolders.valid(p + b, b.uppercase()))
        assertFalse(LibraryFolders.valid(LibraryFolders.PLAYLIST + "../1", b))
        assertFalse(LibraryFolders.valid(n + c, " trim "))
    }

    @Test fun settingsWireAcceptsFieldsBeforeNamesAndLocalWriteFailuresNeverPublish() {
        val fallback = object : SyncAdapter {
            override val types = setOf("setting")
            override fun snapshot(journal: SyncJournalView) = mapOf(SyncKey("setting", "other") to JsonPrimitive("ok"))
            override fun apply(change: SyncChange, journal: SyncJournalView) = change.key == "other"
        }
        val journal = SyncJournal()
        var writes = 0
        var allowed = true
        val store = FolderStore(emptyMap(), { allowed }, { writes++ })
        val wire = FolderSync(store, fallback)
        fun receive(key: String, value: String?) = wire.apply(SyncChange("setting", key, value?.let(::JsonPrimitive) ?: JsonNull, 7), journal)
        assertTrue(receive("other", "ok"))
        assertFalse(receive("foreign", "keep"))
        assertTrue(receive(entry, a))
        assertTrue(receive(n + a, "A"))
        assertEquals(0, writes)
        val tree = LibraryFolders(store.rows.value)
        assertEquals(a, tree.playlists["list:12"])
        assertTrue(store.apply(checkNotNull(tree.create("B", a, b))))
        assertEquals(1, writes)
        assertEquals(JsonPrimitive(a), wire.snapshot(journal)[SyncKey("setting", p + b)])
        allowed = false
        assertFalse(store.apply(checkNotNull(tree.rename(a, "renamed"))))
        assertEquals("A", store.rows.value[n + a])
        allowed = true
        assertTrue(receive(n + a, ""))
        assertEquals(JsonPrimitive(""), wire.snapshot(journal)[SyncKey("setting", n + a)])
        assertTrue(receive(n + a, null))
        assertNull(wire.snapshot(journal)[SyncKey("setting", n + a)])
        assertFalse(wire.apply(SyncChange("setting", n + b, JsonPrimitive(5), 8), journal))
        assertEquals(1, writes)
    }
}
