package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Test

// Сценарии `ios/SonarTests/StoreAdaptersTests.swift`: два «телефона» через сервер в памяти, настоящие хранилища.

class StoreAdaptersTest {
    private val server = MemorySyncServer()
    private val a = StoreDevice("dev-a")
    private val b = StoreDevice("dev-b")

    private fun both() = runBlocking {
        a.sync(server)
        b.sync(server)
        a.sync(server)
    }

    @Test
    fun likeOnAArrivesOnB() {
        a.library.toggleLike(testTrack(1))

        both()

        assertEquals(listOf("sc:1"), b.likedRefs())
        assertEquals("T1", b.library.liked.value.single().title)
        assertNotNull(server.value("like", "sc:1"))
    }

    @Test
    fun unlikeOnAArrivesOnB() {
        a.library.toggleLike(testTrack(1))
        a.library.toggleLike(testTrack(2))
        both()
        a.tick()
        a.library.toggleLike(testTrack(1))

        both()

        assertEquals(listOf("sc:2"), b.likedRefs())
        assertEquals(JsonNull, server.value("like", "sc:1"))
    }

    @Test
    fun likeOrderIsTheSameOnBothDevices() {
        for (id in 1..3) {
            a.library.toggleLike(testTrack(id))
            a.tick(1000)
        }

        both()

        assertEquals(listOf("sc:3", "sc:2", "sc:1"), b.likedRefs())
    }

    @Test
    fun dragOnAChangesOrderOnB() {
        for (id in 1..3) {
            a.library.toggleLike(testTrack(id))
            a.tick(1000)
        }
        both()
        a.tick(1000)
        // sc:1 с конца наверх
        a.library.moveLiked(setOf(2), 0)

        both()

        assertEquals(listOf("sc:1", "sc:3", "sc:2"), a.likedRefs())
        assertEquals(a.likedRefs(), b.likedRefs())
    }

    @Test
    fun appliedLikesAreNotPublishedBack() {
        a.library.toggleLike(testTrack(1))
        a.library.toggleLike(testTrack(2))
        runBlocking { a.sync(server) }

        runBlocking { b.sync(server) }

        assertEquals(0, b.engine.pendingCount)
        assertEquals(0, b.engine.scan())
        assertEquals(2, b.likedRefs().size)
    }

    @Test
    fun dislikeKeepsArtistAndTravels() {
        a.library.toggleLike(testTrack(1, artist = "Muse"))
        a.library.toggleDislike(testTrack(1, artist = "Muse"))

        both()

        assertTrue(b.library.isDisliked("sc:1"))
        assertEquals("Muse", server.value("dislike", "sc:1")!!["artist"].string)
    }

    @Test
    fun undislikeTravels() {
        a.library.toggleDislike(testTrack(1))
        both()
        a.tick()
        a.library.toggleDislike(testTrack(1))

        both()

        assertTrue(b.library.disliked.value.isEmpty())
    }

    @Test
    fun trackPrefsTravelNormalized() {
        a.library.rememberSound("""{"rate":1.2549,"pitch":0,"linked":false,"reverb":0,"space":0}""", "sc:1")
        a.library.rememberSource(ServiceID.Ym, "sc:1")
        a.library.rememberMoods(listOf("chill", "night"), "sc:1")

        both()

        val pref = server.value("track_pref", "sc:1")
        assertEquals("1.25", pref!!["speed"].toString())
        assertNotNull(b.library.sound("sc:1"))
        assertTrue(b.library.sound("sc:1")!!.contains("1.25"))
        assertEquals(ServiceID.Ym, b.library.source("sc:1"))
        assertEquals(listOf("night", "chill"), b.library.moods("sc:1"))
    }

    @Test
    fun forgettingSoundTravels() {
        a.library.rememberSound("""{"rate":1.5}""", "sc:1")
        both()
        a.tick()
        a.library.rememberSound(null, "sc:1")

        both()

        assertNull(b.library.sound("sc:1"))
    }

    @Test
    fun lyricsOffsetFromAnotherDeviceSurvivesOurEdits() {
        // сдвиг текста с ПК лежит в журнале: правка звука на телефоне его не затирает
        val pc = SyncDevice("pc", tempDir(), likes = MapAdapter("track_pref"))
        pc.likes.values["sc:1"] = com.folzy.sonar.core.model.SonarJson.parseToJsonElement(
            """{"speed":null,"lyrics_offset_ms":300,"sound":null,"source":null,"moods":null}""",
        )
        runBlocking { pc.sync(server) }
        runBlocking { a.sync(server) }
        a.tick()

        a.library.rememberMoods(listOf("chill"), "sc:1")
        runBlocking { a.sync(server) }

        assertEquals("300", server.value("track_pref", "sc:1")!!["lyrics_offset_ms"].toString())
    }

    @Test
    fun albumAndArtistFollowsTravel() {
        a.playlists.toggleSave(Album(ref = "sc:al1", title = "Alb", artist = "Art"))
        a.playlists.toggleFollow(Artist(ref = "sc:ar1", name = "Art"))

        both()

        assertTrue(b.playlists.isSaved("sc:al1"))
        assertTrue(b.playlists.isFollowed("sc:ar1"))
        assertEquals("album", server.value("like", "sc:al1")!!["kind"].string)
    }

    @Test
    fun unfollowTravels() {
        a.playlists.toggleFollow(Artist(ref = "sc:ar1", name = "Art"))
        both()
        a.tick()
        a.playlists.toggleFollow(Artist(ref = "sc:ar1", name = "Art"))

        both()

        assertTrue(!b.playlists.isFollowed("sc:ar1"))
    }

    // --- LikeOrder

    @Test
    fun likeOrderTimesAreStrictlyDescendingAndKeepKnown() {
        val order = listOf("a", "b", "c", "d")
        val known = mapOf("a" to 4000L, "c" to 2000L, "d" to 1000L)

        val times = LikeOrder.addedTimes(order, known, now = 9000)

        assertEquals(4000L, times[0])
        assertEquals(listOf(2000L, 1000L), times.drop(2))
        assertTrue(times[1] in 2001..3999)
        assertTrue(times.zipWithNext().all { (x, y) -> x > y })
    }

    @Test
    fun likeOrderAssignsNowToNewcomersOnTop() {
        val times = LikeOrder.addedTimes(listOf("new", "old"), mapOf("old" to 1000L), now = 5000)

        assertEquals(5000L, times[0])
        assertEquals(1000L, times[1])
    }

    @Test
    fun likeOrderMovedOneKeepsOthers() {
        // «b» перенесён наверх: его время теперь выше «a», остальные не менялись
        val times = LikeOrder.addedTimes(listOf("b", "a", "c"), mapOf("a" to 3000L, "b" to 2000L, "c" to 1000L), now = 100)

        assertEquals(listOf(3000L, 1000L), listOf(times[1], times[2]))
        assertTrue(times[0] > 3000)
    }

    @Test
    fun likeOrderInsertIndex() {
        assertEquals(1, LikeOrder.insertIndex(3000, listOf(4000, 2000, 1000)))
        assertEquals(0, LikeOrder.insertIndex(9000, listOf(4000)))
        assertEquals(1, LikeOrder.insertIndex(1, listOf(4000)))
    }

    @Test
    fun trackSoundNormalizes() {
        val sound = TrackSoundSync.toSync("""{"rate":3.0,"pitch":0.04}""")!!

        assertEquals("2.0", sound["rate"].toString())
        assertEquals("0.0", sound["pitch"].toString())
        assertNull(TrackSoundSync.toSync("не json"))
        assertNull(TrackSoundSync.toSync("""{"pitch":1}"""))
    }
}
