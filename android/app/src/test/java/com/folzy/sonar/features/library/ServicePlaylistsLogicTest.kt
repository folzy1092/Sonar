package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.ImportHead
import com.folzy.sonar.core.importer.ImportProgress
import com.folzy.sonar.core.importer.ImportSaved
import com.folzy.sonar.core.importer.ImportState
import com.folzy.sonar.core.importer.ImportStatus
import com.folzy.sonar.core.importer.ImportStep
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.storage.SonarPlaylist
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.Test

/** Плейлисты сервисов в Медиатеке, кнопка «В мои» и состояния экрана переноса: те же правила, что на iPhone. */
class ServicePlaylistsLogicTest {
    private fun sc(id: String, title: String = id, owner: String = "Ян", count: Int = 3) = ServicePlaylist("scpl:$id", title, owner, null, count)

    private fun ym(id: String, title: String = id, owner: String = "Ян", count: Int = 3) = ServicePlaylist("ympl:$id", title, owner, null, count)

    private val likes = ServicePlaylist("scpl:me:likes", "Лайки", "Ян", null, 120)

    // region блок в Медиатеке

    @Test
    fun `block shows only services with playlists`() {
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp), LibraryServices.all.map { it.id })
    }

    @Test
    fun `unknown selected service falls back to the first`() {
        assertEquals(ServiceID.Sc, LibraryServices.current(null).id)
        assertEquals(ServiceID.Sc, LibraryServices.current("zz").id)
        assertEquals(ServiceID.Ym, LibraryServices.current("ym").id)
    }

    @Test
    fun `next service goes round`() {
        assertEquals(ServiceID.Ym, LibraryServices.next(ServiceID.Sc))
        assertEquals(ServiceID.Yt, LibraryServices.next(ServiceID.Ym))
        assertEquals(ServiceID.Sp, LibraryServices.next(ServiceID.Yt))
        assertEquals(ServiceID.Sc, LibraryServices.next(ServiceID.Sp))
    }

    @Test
    fun `moved playlists are hidden from the block`() {
        val all = listOf(sc("1"), sc("2"), ym("1"))
        assertEquals(listOf("scpl:2"), LibraryServices.playlists(all, ServiceID.Sc, moved = setOf("scpl:1")).map { it.ref })
        assertEquals(listOf("ympl:1"), LibraryServices.playlists(all, ServiceID.Ym, moved = emptySet()).map { it.ref })
    }

    @Test
    fun `moved refs come from own playlists with a source`() {
        val own = listOf(SonarPlaylist("a", "A", sourceRef = "scpl:1"), SonarPlaylist("b", "B"))
        assertEquals(setOf("scpl:1"), LibraryServices.moved(own))
    }

    @Test
    fun `service is connected when it returned any playlist`() {
        val all = listOf(sc("1"))
        assertTrue(LibraryServices.connected(all, ServiceID.Sc))
        assertFalse(LibraryServices.connected(all, ServiceID.Ym))
    }

    @Test
    fun `search matches title or owner ignoring case`() {
        val all = listOf(sc("1", "Дорога", owner = "Ян"), sc("2", "Ночь", owner = "Мила"))
        assertEquals(listOf("scpl:1"), LibraryServices.matching(all, "  ДОР ").map { it.ref })
        assertEquals(listOf("scpl:2"), LibraryServices.matching(all, "мила").map { it.ref })
        assertEquals(2, LibraryServices.matching(all, "  ").size)
        assertTrue(LibraryServices.matching(all, "xyz").isEmpty())
    }

    @Test
    fun `caption names the service on likes and the count elsewhere`() {
        assertEquals("SoundCloud", LibraryServices.caption(likes, "SoundCloud"))
        assertEquals("3 трека", LibraryServices.caption(sc("1", count = 3), "SoundCloud"))
        assertEquals("Ян", LibraryServices.caption(sc("1", count = 0), "SoundCloud"))
    }

    @Test
    fun `content is loading until the first list arrives`() {
        assertEquals(LibraryServices.Content.Loading, LibraryServices.content(emptyList(), ServiceID.Sc, emptySet(), loading = true))
    }

    @Test
    fun `content for a service without playlists asks to connect and never spins`() {
        val all = listOf(sc("1"))
        assertEquals(LibraryServices.Content.NotConnected, LibraryServices.content(all, ServiceID.Ym, emptySet(), loading = false))
        assertEquals(LibraryServices.Content.NotConnected, LibraryServices.content(emptyList(), ServiceID.Sc, emptySet(), loading = false))
        assertEquals(LibraryServices.Content.NotConnected, LibraryServices.content(all, ServiceID.Ym, emptySet(), loading = true))
    }

    @Test
    fun `content when everything is moved says so`() {
        val all = listOf(sc("1"))
        assertEquals(LibraryServices.Content.AllMoved, LibraryServices.content(all, ServiceID.Sc, setOf("scpl:1"), loading = false))
    }

    @Test
    fun `spotify playlists get their own tiles and a connected mark`() {
        val likesSp = ServicePlaylist("sppl:likes", "Любимые треки", "Ли", null, 40)
        val mine = ServicePlaylist("sppl:37i9dQZF1DXcBWIGoYBM5M", "Дорога", "Ли", null, 12)
        val all = listOf(sc("1"), likesSp, mine)

        assertTrue(LibraryServices.connected(all, ServiceID.Sp))
        assertEquals(LibraryServices.Content.Tiles(listOf(likesSp, mine)), LibraryServices.content(all, ServiceID.Sp, emptySet(), loading = false))
        assertEquals(LibraryServices.Content.NotConnected, LibraryServices.content(listOf(sc("1")), ServiceID.Sp, emptySet(), loading = false))
        assertEquals("Spotify", LibraryServices.caption(likesSp, "Spotify"))
        assertEquals("12 треков", LibraryServices.caption(mine, "Spotify"))
    }

    @Test
    fun `content lists tiles`() {
        val all = listOf(sc("1"), sc("2"))
        val content = LibraryServices.content(all, ServiceID.Sc, setOf("scpl:1"), loading = false)
        assertEquals(LibraryServices.Content.Tiles(listOf(sc("2"))), content)
    }

    // endregion

    // region загрузка и видимость

    private fun status(sc: String? = null, ym: String? = null, yt: String? = null, sp: String? = null) =
        MusicCore.Status(
            sc?.let { ServiceAccount(name = it, uid = it) },
            ym?.let { ServiceAccount(name = it) },
            yt?.let { ServiceAccount(name = it) },
            sp?.let { ServiceAccount(name = it) },
        )

    @Test
    fun `reload key follows accounts`() {
        assertEquals("-|-|-|-", LibraryServices.reloadKey(status()))
        assertEquals("u1|-|-|-", LibraryServices.reloadKey(status(sc = "u1")))
        assertEquals("u1|Мила|-|-", LibraryServices.reloadKey(status(sc = "u1", ym = "Мила")))
        assertEquals("-|-|Ян|-", LibraryServices.reloadKey(status(yt = "Ян")))
        assertEquals("-|-|-|Ли", LibraryServices.reloadKey(status(sp = "Ли")))
    }

    @Test
    fun `block is absent without a connected service`() {
        assertFalse(LibraryServices.anyConnected(status()))
        assertTrue(LibraryServices.anyConnected(status(ym = "Мила")))
        assertTrue(LibraryServices.anyConnected(status(yt = "Ян")))
        assertTrue(LibraryServices.anyConnected(status(sp = "Ли")))
        assertFalse(LibraryServices.visible(connected = false, loadedOnce = false, playlists = emptyList()))
    }

    @Test
    fun `block hides after the first load brought nothing`() {
        assertTrue(LibraryServices.visible(connected = true, loadedOnce = false, playlists = emptyList()))
        assertFalse(LibraryServices.visible(connected = true, loadedOnce = true, playlists = emptyList()))
        assertTrue(LibraryServices.visible(connected = true, loadedOnce = true, playlists = listOf(sc("1"))))
    }

    @Test
    fun `reload throttle`() {
        val now = 1_000_000L
        assertFalse(LibraryServices.shouldReload(false, "k", "k", now, now - 1_000, loading = false))
        assertTrue(LibraryServices.shouldReload(true, "k", "k", now, now - 1_000, loading = false))
        assertTrue(LibraryServices.shouldReload(false, "k2", "k", now, now - 1_000, loading = false))
        assertTrue(LibraryServices.shouldReload(false, "k", "k", now, now - 300_001, loading = false))
        assertFalse(LibraryServices.shouldReload(false, "k", "k", now, now - 300_000, loading = false))
        assertFalse(LibraryServices.shouldReload(true, "k2", "k", now, 0, loading = true))
        assertTrue(LibraryServices.shouldReload(false, "k", null, now, now, loading = false))
    }

    // endregion

    // region «В мои»

    @Test
    fun `save button depends on an existing copy`() {
        assertEquals(SaveButton.SaveToMine, ServicePlaylistLogic.button(null))
        assertEquals(SaveButton.AlreadyInSonar, ServicePlaylistLogic.button(SonarPlaylist("a", "A", sourceRef = "scpl:1")))
        assertFalse(ServicePlaylistLogic.canSave(0))
        assertTrue(ServicePlaylistLogic.canSave(1))
    }

    // endregion

    // region экран переноса

    private fun track(n: Int) = Track(ref = "sc:$n", title = "T$n", artist = "A$n")

    private val head = ImportHead(ServiceID.Sc, album = false, title = "Дорога", owner = "Ян", coverUrl = null, total = 3, source = "scpl:1")

    private fun progress(
        steps: List<ImportStep?> = listOf(null, null, null),
        running: Boolean = true,
        error: String? = null,
        saved: ImportSaved? = null,
        withHead: Boolean = true,
    ) = ImportProgress(
        state = if (withHead) ImportState(head, (1..3).map(::track), steps) else ImportState.Empty,
        running = running,
        error = error,
        saved = saved,
    )

    private fun found(i: Int) = ImportStep(i, ImportStatus.Found, track(i + 10))

    private fun missing(i: Int) = ImportStep(i, ImportStatus.Missing, null)

    @Test
    fun `no link asks for one`() {
        assertEquals(ImportScreenState.Ask, ImportLogic.state("", ImportProgress()))
    }

    @Test
    fun `link without head reads`() {
        assertEquals(ImportScreenState.Reading, ImportLogic.state("https://x", progress(withHead = false)))
    }

    @Test
    fun `error wins and carries its reason`() {
        val state = ImportLogic.state("https://x", progress(withHead = false, running = false, error = "SoundCloud: не нашлось"))
        assertEquals(ImportScreenState.Failed("SoundCloud: не нашлось"), state)
    }

    @Test
    fun `running import cannot be saved and hides missing`() {
        val state = assertIs<ImportScreenState.Loaded>(ImportLogic.state("https://x", progress(listOf(found(0), missing(1), null))))
        assertTrue(state.running)
        assertFalse(state.canSave)
        assertFalse(state.showMissing)
        assertEquals(1, state.summary.matched)
    }

    @Test
    fun `finished import with matches can be saved and lists missing`() {
        val state = assertIs<ImportScreenState.Loaded>(
            ImportLogic.state("https://x", progress(listOf(found(0), missing(1), found(2)), running = false)),
        )
        assertTrue(state.canSave)
        assertTrue(state.showMissing)
        assertEquals(listOf(1), state.summary.missing)
    }

    @Test
    fun `finished import without matches cannot be saved`() {
        val state = assertIs<ImportScreenState.Loaded>(
            ImportLogic.state("https://x", progress(listOf(missing(0), missing(1), missing(2)), running = false)),
        )
        assertFalse(state.canSave)
        assertTrue(state.showMissing)
    }

    @Test
    fun `saved import exposes the playlist to open`() {
        val state = assertIs<ImportScreenState.Loaded>(
            ImportLogic.state("https://x", progress(listOf(found(0), found(1), found(2)), running = false, saved = ImportSaved.Created("pl_1"))),
        )
        assertEquals("pl_1", state.savedId)
        assertFalse(state.showMissing)
    }

    // endregion
}
