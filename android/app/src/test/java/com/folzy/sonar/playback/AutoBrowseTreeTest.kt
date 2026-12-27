package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.storage.PlaylistSelection
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Дерево для Android Auto: корень, разделы, страницы, пустое и неизвестное, офлайн, выбор трека → очередь.
class AutoBrowseTreeTest {
    private fun track(n: Int, cover: String? = "https://img/$n.jpg") =
        Track(ref = "sc:$n", title = "Песня $n", artist = "Артист $n", durationMs = 180_000, coverUrl = cover)

    private class FakeSource(
        override val liked: List<Track> = emptyList(),
        override val playlists: List<AutoPlaylist> = emptyList(),
        override val recent: List<Track> = emptyList(),
        override val filter: OfflineFilter = OfflineFilter.all,
        override val offline: Boolean = false,
    ) : AutoSource

    private fun ids(nodes: List<AutoNode>) = nodes.map { it.id }

    private val three = (1..3).map { track(it) }
    private val full = FakeSource(
        liked = three,
        playlists = listOf(AutoPlaylist("pl_a", "Дорога", three.take(2)), AutoPlaylist("pl_b", "Спорт", listOf(track(9)))),
        recent = listOf(track(7)),
    )

    @Test
    fun pauseWhileReadingCarSelectionRejectsBothQueueAndMix() {
        val tree = AutoBrowseTree(full)
        for (id in listOf("liked/sc:2", "mix")) {
            val selected = AutoPlaySelection()
            PlaybackCommands.pauseRequested()
            val started = selected.start(tree.playRequest(id)) { error("После паузы не запускать $id") }
            assertEquals(false, started)
        }
    }

    @Test
    fun newCarSelectionWinsEvenIfOlderLookupReturnsFirst() {
        val tree = AutoBrowseTree(full)
        val old = AutoPlaySelection()
        val current = AutoPlaySelection()
        assertEquals(false, old.start(tree.playRequest("mix")) { error("Устаревший Mix") })
        assertTrue(current.start(tree.playRequest("liked/sc:2")) {
            assertEquals(1, (it as AutoPlay.Queue).index)
            true
        })
    }

    @Test
    fun accountRoundTripWhileReadingCarSelectionRejectsOldQueue() {
        val selected = AutoPlaySelection()
        val original = PlaybackCommands.poster
        try {
            PlaybackCommands.poster = { it() }
            PlaybackCommands.forgetQueue()
            PlaybackCommands.adoptAccount()
            assertEquals(false, selected.start(AutoBrowseTree(full).playRequest("liked/sc:2")) {
                error("Прежний аккаунт")
            })
        } finally {
            PlaybackCommands.poster = original
        }
    }

    @Test
    fun rootHoldsMixAndEverySectionWithContent() {
        val tree = AutoBrowseTree(full)

        val root = tree.children(AutoBrowseTree.ROOT, 0, 50)

        assertEquals(listOf("mix", "liked", "playlists", "recent"), ids(root))
        assertEquals(AutoNode.Kind.Wave, root[0].kind)
        assertTrue(root.drop(1).all { it.kind == AutoNode.Kind.Folder && !it.isPlayable })
        assertTrue(root[0].isPlayable)
    }

    @Test
    fun emptySectionsAreHiddenFromRootButMixStays() {
        val tree = AutoBrowseTree(FakeSource())

        assertEquals(listOf("mix"), ids(tree.children(AutoBrowseTree.ROOT, 0, 50)))
        assertEquals(emptyList(), tree.children(AutoBrowseTree.LIKED, 0, 50))
        assertEquals(emptyList(), tree.children(AutoBrowseTree.PLAYLISTS, 0, 50))
        assertEquals(emptyList(), tree.children(AutoBrowseTree.RECENT, 0, 50))
    }

    @Test
    fun likedChildrenAreTracksWithTheirOwnIds() {
        val tree = AutoBrowseTree(full)

        val liked = tree.children(AutoBrowseTree.LIKED, 0, 50)

        assertEquals(listOf("liked/sc:1", "liked/sc:2", "liked/sc:3"), ids(liked))
        assertEquals("Песня 1", liked[0].title)
        assertEquals("Артист 1", liked[0].subtitle)
        assertEquals("https://img/1.jpg", liked[0].artworkUri)
        assertEquals(180_000L, liked[0].durationMs)
        assertTrue(liked.all { it.kind == AutoNode.Kind.Track && it.isPlayable })
    }

    @Test
    fun playlistsAreFoldersAndOpenIntoTheirTracks() {
        val tree = AutoBrowseTree(full)

        val lists = tree.children(AutoBrowseTree.PLAYLISTS, 0, 50)
        val inside = tree.children("pl:pl_a", 0, 50)

        assertEquals(listOf("pl:pl_a", "pl:pl_b"), ids(lists))
        assertEquals("Дорога", lists[0].title)
        assertEquals(listOf("pl:pl_a/sc:1", "pl:pl_a/sc:2"), ids(inside))
    }

    @Test
    fun recentChildrenAreTracks() {
        val tree = AutoBrowseTree(full)

        assertEquals(listOf("recent/sc:7"), ids(tree.children(AutoBrowseTree.RECENT, 0, 50)))
    }

    @Test
    fun pagesSplitChildrenAndLastPageIsShort() {
        val tree = AutoBrowseTree(FakeSource(liked = (1..5).map { track(it) }))

        assertEquals(listOf("liked/sc:1", "liked/sc:2"), ids(tree.children("liked", 0, 2)))
        assertEquals(listOf("liked/sc:3", "liked/sc:4"), ids(tree.children("liked", 1, 2)))
        assertEquals(listOf("liked/sc:5"), ids(tree.children("liked", 2, 2)))
        assertEquals(emptyList(), tree.children("liked", 3, 2))
    }

    @Test
    fun hugePageSizeAndBadPageDoNotOverflowOrThrow() {
        val tree = AutoBrowseTree(full)

        assertEquals(3, tree.children("liked", 0, Int.MAX_VALUE).size)
        assertEquals(emptyList(), tree.children("liked", Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(emptyList(), tree.children("liked", -1, 10))
        assertEquals(emptyList(), tree.children("liked", 0, 0))
    }

    @Test
    fun unknownIdsGiveNothing() {
        val tree = AutoBrowseTree(full)

        assertEquals(emptyList(), tree.children("nope", 0, 50))
        assertEquals(emptyList(), tree.children("pl:missing", 0, 50))
        assertEquals(emptyList(), tree.children("liked/sc:1", 0, 50), "у трека детей нет")
        assertNull(tree.node("nope"))
        assertNull(tree.node("liked/sc:404"))
        assertNull(tree.node("pl:missing"))
        assertNull(tree.playRequest("nope"))
        assertNull(tree.playRequest("liked/sc:404"))
        assertNull(tree.playRequest("liked"), "папку не играем")
        assertNull(tree.playRequest("liked/"))
    }

    @Test
    fun nodeFindsRootFoldersAndTracks() {
        val tree = AutoBrowseTree(full)

        assertEquals("root", tree.node("root")?.id)
        assertEquals(AutoNode.Kind.Folder, tree.node("liked")?.kind)
        assertEquals(AutoNode.Kind.Wave, tree.node("mix")?.kind)
        assertEquals("Песня 2", tree.node("liked/sc:2")?.title)
        assertEquals("Дорога", tree.node("pl:pl_a")?.title)
    }

    @Test
    fun mixPlaysTheWave() {
        assertEquals(AutoPlay.Wave, AutoBrowseTree(full).playRequest("mix"))
    }

    @Test
    fun pickedTrackStartsSectionQueueFromIt() {
        val tree = AutoBrowseTree(full)

        val request = tree.playRequest("liked/sc:2")

        assertEquals(AutoPlay.Queue(three, 1, "Любимые"), request)
    }

    @Test
    fun pickedPlaylistTrackStartsPlaylistQueueWithItsName() {
        val tree = AutoBrowseTree(full)

        val request = tree.playRequest("pl:pl_a/sc:2") as AutoPlay.Queue

        assertEquals(listOf("sc:1", "sc:2"), request.tracks.map { it.ref })
        assertEquals(1, request.index)
        assertEquals("Дорога", request.context)
    }

    @Test
    fun trackRefWithSlashKeepsItsWholeRef() {
        val odd = Track(ref = "yt:a/b", title = "t", artist = "a")
        val tree = AutoBrowseTree(FakeSource(liked = listOf(odd)))

        val id = tree.children("liked", 0, 10).single().id

        assertEquals("liked/yt:a/b", id)
        assertEquals(0, (tree.playRequest(id) as AutoPlay.Queue).index)
    }

    @Test
    fun offlineKeepsOnlyAvailableTracksAndDropsEmptyPlaylists() {
        val onDevice = setOf("sc:2", "sc:9")
        val tree = AutoBrowseTree(
            FakeSource(
                liked = three,
                playlists = full.playlists + AutoPlaylist("pl_c", "Только сеть", listOf(track(5))),
                recent = listOf(track(7)),
                filter = OfflineFilter { it in onDevice },
                offline = true,
            ),
        )

        assertEquals(listOf("liked", "playlists"), ids(tree.children("root", 0, 50)), "Sonar Mix офлайн не показываем")
        assertNull(tree.node("mix"))
        assertNull(tree.playRequest("mix"))
        assertEquals(listOf("liked/sc:2"), ids(tree.children("liked", 0, 50)))
        assertEquals(listOf("pl:pl_a", "pl:pl_b"), ids(tree.children("playlists", 0, 50)))
        assertEquals(listOf("pl:pl_a/sc:2"), ids(tree.children("pl:pl_a", 0, 50)))
        assertNull(tree.node("liked/sc:1"))
        assertNull(tree.playRequest("liked/sc:1"))
        assertNotNull(tree.playRequest("liked/sc:2"))
        assertEquals(0, (tree.playRequest("liked/sc:2") as AutoPlay.Queue).index, "очередь — только то, что играет без сети")
    }

    @Test
    fun artworkIsRemoteOnlyAndMissingOffline() {
        val tracks = listOf(track(1), track(2, cover = "file:///data/cover.jpg"), track(3, cover = null))
        val online = AutoBrowseTree(FakeSource(liked = tracks, playlists = listOf(AutoPlaylist("p", "П", tracks, "https://img/p.jpg"))))
        val offline = AutoBrowseTree(
            FakeSource(liked = tracks, playlists = listOf(AutoPlaylist("p", "П", tracks, "https://img/p.jpg")), offline = true),
        )

        assertEquals(listOf("https://img/1.jpg", null, null), online.children("liked", 0, 5).map { it.artworkUri })
        assertEquals("https://img/p.jpg", online.children("playlists", 0, 5).single().artworkUri)
        assertEquals(listOf(null, null, null), offline.children("liked", 0, 5).map { it.artworkUri })
        assertNull(offline.children("playlists", 0, 5).single().artworkUri)
    }

    @Test fun carUsesEntryIdsBeforeOfflinePaginationAndRejectsStaleSelections() {
        val dir = java.nio.file.Files.createTempDirectory("android-auto").toFile()
        try {
            val store = PlaylistStore(File(dir, "playlists"), writer = Executor { it.run() })
            val songs = (1..512).map { if (it == 500 || it == 501) track(499) else track(it) }
            val id = store.createSetCopy("Копии", songs)!!
            val folder = "pl:$id"
            var testing = false
            var owner = 1L
            store.limited = { testing }
            store.ownerGeneration = { owner }
            val source = object : AutoSource {
                override val offline = true
                override val filter = OfflineFilter { it.substringAfter(":").toInt() >= 471 }
                override val liked = listOf(track(512))
                override val recent = emptyList<Track>()
                override val playlists: List<AutoPlaylist> get() {
                    val current = store.playlist(id)!!
                    return listOf(AutoPlaylist(id, current.name, current.tracks, selection = store.selection(current, owner, offline)))
                }
                override fun current(selection: PlaylistSelection) = selection.current(store, owner, offline)
            }
            val tree = AutoBrowseTree(source)
            val before = tree.children(folder, 0, 100)
            assertEquals(42, before.size)
            assertEquals(42, before.map { it.id }.toSet().size)
            val pending = tree.playRequest(before[30].id)
            testing = true
            assertEquals(false, AutoPlaySelection().start(pending) { error("Режим изменился") })
            assertNull(tree.node(before[30].id))
            assertNull(tree.playRequest(before[30].id))
            assertNull(tree.playRequest("$folder/sc:499"))
            assertNotNull(tree.playRequest("liked/sc:512"))
            assertEquals(10, tree.children(folder, 1, 20).size)
            val second = tree.playRequest(before[29].id) as AutoPlay.Queue
            assertEquals(29, second.index)
            assertEquals(30, second.tracks.size)
            val saved = source.playlists.single().selection!!.access.ids
            assertEquals(saved[499], second.sources.playlists.getValue(29).itemId)
            assertEquals(saved.drop(500).toSet(), second.sources.tail?.pending)
            assertEquals(30, second.sources.playlists.values.map { it.queueId }.toSet().size)
            assertTrue(AutoPlaySelection().start(second) { true })
            owner++
            assertNull(tree.playRequest(before[29].id))
            assertEquals(false, AutoPlaySelection().start(second) { error("Профиль изменился") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
