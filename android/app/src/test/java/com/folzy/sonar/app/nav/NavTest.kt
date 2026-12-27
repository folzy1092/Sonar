package com.folzy.sonar.app.nav

import com.folzy.sonar.features.settings.SettingsEntry
import com.folzy.sonar.features.settings.settingsRoute

import com.folzy.sonar.app.root.Tab
import com.folzy.sonar.core.stats.RecapRef
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NavTest {
    @Test
    fun settingsPagesRestoreToTheCorrectTabAndPopBackToTheOriginalDirectory() {
        for (pane in SettingsEntry.entries) {
            val child = pane.settingsRoute()
            val open = NavStacks().push(Tab.profile, child)
            val restored = NavStacks.decode(open.encode())
            assertEquals(child, restored.top(Tab.profile).route)
            assertEquals(Route.Settings, restored.pop(Tab.profile).top(Tab.profile).route)
            assertEquals(Route.Home, restored.top(Tab.home).route)
        }
    }

    @Test
    fun finishRoomPreservesChatEntryAndOtherScreensWithoutRevivingRoom() {
        val chat = NavStacks().push(Tab.search, Route.Thread("dm"))
        val open = chat.push(Tab.search, Route.Rooms).push(Tab.home, Route.Rooms)
        val after = NavStacks.decode(open.encode()).finishRoom { it == "dm" }
        assertEquals(chat.top(Tab.search), after.top(Tab.search))
        assertEquals(Route.Community, after.top(Tab.home).route)
        assertEquals(Route.Home, after.pop(Tab.home).top(Tab.home).route)
        val removed = open.finishRoom { false }
        assertEquals(Route.Community, removed.top(Tab.search).route)
        assertEquals(Route.Search, removed.pop(Tab.search).top(Tab.search).route)
        val elsewhere = open.push(Tab.search, artist)
        val cleaned = elsewhere.finishRoom { true }
        assertEquals(elsewhere.top(Tab.search), cleaned.top(Tab.search))
        assertEquals(chat.top(Tab.search), cleaned.pop(Tab.search).top(Tab.search))
    }

    private val artist = Route.Artist("sca:1", "Radiohead")
    private val album = Route.Album("ymb:2", "OK Computer")

    @Test
    fun `only favorites and ordinary playlists pin search with the navigation controls`() {
        assertTrue(Route.Liked.pinsPlaylistControls)
        assertTrue(Route.Playlist("p", "Road").pinsPlaylistControls)
        listOf(Route.Library, Route.Search, Route.Downloaded, artist, album, Route.Settings,
            Route.SmartPlaylist("sm_1"), Route.ServicePlaylist("sc:2", "Set")).forEach {
            assertFalse(it.pinsPlaylistControls)
        }
    }

    @Test
    fun `fresh stacks hold only the root of each tab`() {
        val stacks = NavStacks()

        assertEquals(listOf(Route.Search), stacks.stack(Tab.search).map { it.route })
        assertEquals(Route.Settings, stacks.top(Tab.profile).route)
        assertEquals(Route.Home, stacks.top(Tab.home).route)
        assertEquals(0, stacks.depth(Tab.search))
        assertFalse(stacks.isNested(Tab.search))
    }

    @Test
    fun `push adds a screen on top of the tab and leaves other tabs alone`() {
        val stacks = NavStacks().push(Tab.search, artist).push(Tab.search, album)

        assertEquals(listOf(Route.Search, artist, album), stacks.stack(Tab.search).map { it.route })
        assertEquals(2, stacks.depth(Tab.search))
        assertTrue(stacks.isNested(Tab.search))
        assertEquals(0, stacks.depth(Tab.profile))
    }

    @Test
    fun `pushing the same screen twice in a row opens it once`() {
        val once = NavStacks().push(Tab.search, artist)

        assertSame(once, once.push(Tab.search, artist))
    }

    @Test
    fun `the same screen again after another one is a new entry with a new id`() {
        val stacks = NavStacks().push(Tab.search, artist).push(Tab.search, album).push(Tab.search, artist)

        val ids = stacks.stack(Tab.search).map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun backPreviewDoesNotMutateStacksOrDismissANewerEntry() {
        val nav = NavController()
        nav.push(Tab.search, artist)
        val captured = nav.stacks.top(Tab.search)
        val preview = nav.stacks.pop(Tab.search).top(Tab.search)
        assertEquals(Route.Search, preview.route)
        assertEquals(captured, nav.stacks.top(Tab.search))
        nav.push(Tab.search, album)
        assertFalse(nav.popIfCurrent(Tab.search, captured.id))
        assertEquals(album, nav.stacks.top(Tab.search).route)
        assertTrue(nav.popIfCurrent(Tab.search, nav.stacks.top(Tab.search).id))
        assertEquals(captured, nav.stacks.top(Tab.search))
    }

    @Test
    fun `pop closes the top screen and never the root`() {
        val stacks = NavStacks().push(Tab.search, artist)

        val popped = stacks.pop(Tab.search)

        assertEquals(Route.Search, popped.top(Tab.search).route)
        assertSame(popped, popped.pop(Tab.search))
    }

    @Test
    fun `popToRoot drops the whole stack of the tab`() {
        val stacks = NavStacks().push(Tab.search, artist).push(Tab.search, album).push(Tab.profile, Route.Services)

        val reset = stacks.popToRoot(Tab.search)

        assertEquals(0, reset.depth(Tab.search))
        assertEquals(1, reset.depth(Tab.profile))
        assertSame(reset, reset.popToRoot(Tab.search))
    }

    @Test
    fun `ids of closed screens are not reused`() {
        val first = NavStacks().push(Tab.search, artist)
        val firstId = first.top(Tab.search).id

        val next = first.pop(Tab.search).push(Tab.search, album)

        assertTrue(next.top(Tab.search).id != firstId)
    }

    @Test
    fun `liveIds lists every entry of every tab`() {
        val stacks = NavStacks().push(Tab.search, artist).push(Tab.profile, Route.Services)

        val live = stacks.liveIds()

        assertTrue(stacks.top(Tab.search).id in live)
        assertTrue(stacks.top(Tab.profile).id in live)
        assertTrue(0 in live)
        assertFalse(stacks.pop(Tab.search).liveIds().contains(stacks.top(Tab.search).id))
    }

    @Test
    fun `stacks survive encode and decode`() {
        val stacks = NavStacks().push(Tab.search, artist).push(Tab.search, album).push(Tab.profile, Route.Services)

        val restored = NavStacks.decode(stacks.encode())

        assertEquals(stacks, restored)
        assertEquals(album, restored.top(Tab.search).route)
    }

    @Test
    fun `broken saved text gives clean stacks`() {
        assertEquals(NavStacks(), NavStacks.decode("{not json"))
        assertEquals(NavStacks(), NavStacks.decode(""))
    }

    @Test
    fun `controller reports whether there was anything to close`() {
        val nav = NavController()

        assertFalse(nav.pop(Tab.search))
        nav.push(Tab.search, artist)
        assertTrue(nav.stacks.isNested(Tab.search))
        assertTrue(nav.pop(Tab.search))
        nav.push(Tab.search, artist)
        assertTrue(nav.popToRoot(Tab.search))
        assertFalse(nav.popToRoot(Tab.search))
    }

    @Test
    fun `keys of screens removed from the stack are no longer live`() {
        val opened = NavStacks().push(Tab.search, artist).push(Tab.search, album)
        val artistKey = pageKey(Tab.search, opened.stack(Tab.search)[1].id)
        val albumKey = pageKey(Tab.search, opened.stack(Tab.search)[2].id)
        assertTrue(artistKey in opened.liveKeys() && albumKey in opened.liveKeys())

        val popped = opened.pop(Tab.search)
        assertFalse(albumKey in popped.liveKeys())
        assertTrue(artistKey in popped.liveKeys())

        val root = opened.popToRoot(Tab.search)
        assertFalse(artistKey in root.liveKeys())
        assertTrue(pageKey(Tab.search, NavStacks.rootEntry(Tab.search).id) in root.liveKeys())
    }

    @Test
    fun `stats taste and recap routes open on top of the tab`() {
        val recap = Route.Recap(RecapRef.month(2026, 11))

        val stacks = NavStacks().push(Tab.profile, Route.Stats).push(Tab.profile, recap)
        val home = NavStacks().push(Tab.home, Route.Recap(RecapRef.year(2026))).push(Tab.profile, Route.Taste)

        assertEquals(listOf(Route.Settings, Route.Stats, recap), stacks.stack(Tab.profile).map { it.route })
        assertEquals(Route.Recap(RecapRef.year(2026)), home.top(Tab.home).route)
        assertEquals(Route.Taste, home.top(Tab.profile).route)
    }

    @Test
    fun `recap routes of different periods are different screens`() {
        val stacks = NavStacks().push(Tab.home, Route.Recap(RecapRef.month(2026, 11))).push(Tab.home, Route.Recap(RecapRef.month(2026, 10)))

        assertEquals(2, stacks.depth(Tab.home))
    }

    @Test
    fun `only recap hides the navigation header and the bottom bar`() {
        assertTrue(Route.Recap(RecapRef.year(2026)).isFullScreen)
        listOf(Route.Home, Route.Stats, Route.Taste, Route.Settings, Route.Services, artist, album).forEach { assertFalse(it.isFullScreen) }
    }

    @Test
    fun `downloaded and storage screens survive encode and decode and keep the bar`() {
        val stacks = NavStacks().push(Tab.library, Route.Downloaded).push(Tab.profile, Route.Storage)

        val restored = NavStacks.decode(stacks.encode())

        assertEquals(stacks, restored)
        assertEquals(Route.Downloaded, restored.top(Tab.library).route)
        assertEquals(Route.Storage, restored.top(Tab.profile).route)
        listOf(Route.Downloaded, Route.Storage).forEach { assertFalse(it.isFullScreen) }
    }

    @Test
    fun `updates screens open on top of the profile tab survive encode and decode and keep the bar`() {
        val stacks = NavStacks().push(Tab.profile, Route.Updates).push(Tab.profile, Route.Update)

        val restored = NavStacks.decode(stacks.encode())

        assertEquals(stacks, restored)
        assertEquals(listOf(Route.Settings, Route.Updates, Route.Update), restored.stack(Tab.profile).map { it.route })
        listOf(Route.Updates, Route.Update).forEach { assertFalse(it.isFullScreen) }
    }

    @Test
    fun `stats with a recap survive encode and decode`() {
        val month = Route.Recap(RecapRef.month(2026, 3))
        val year = Route.Recap(RecapRef.year(2025))
        val stacks = NavStacks().push(Tab.profile, Route.Stats).push(Tab.profile, month).push(Tab.home, year).push(Tab.profile, Route.Taste)

        val restored = NavStacks.decode(stacks.encode())

        assertEquals(stacks, restored)
        assertEquals(year, restored.top(Tab.home).route)
        assertTrue("month-2026-03" in stacks.encode())
    }

    @Test
    fun `saved recap with an unknown period gives clean stacks`() {
        val good = NavStacks().push(Tab.home, Route.Recap(RecapRef.month(2026, 3))).encode()

        assertEquals(NavStacks(), NavStacks.decode(good.replace("month-2026-03", "month-2026-13")))
        assertEquals(NavStacks(), NavStacks.decode(good.replace("month-2026-03", "week-1")))
    }

    @Test
    fun `parseRecapRef reads the recap key back`() {
        assertEquals(RecapRef.month(2026, 11), parseRecapRef("month-2026-11"))
        assertEquals(RecapRef.year(2025), parseRecapRef("year-2025"))
        listOf("", "month", "month-2026", "month-2026-00", "month-2026-xx", "year-2026-1", "decade-2020", "year-x").forEach {
            assertNull(parseRecapRef(it), it)
        }
        listOf(RecapRef.month(2026, 1), RecapRef.month(2026, 12), RecapRef.year(1999)).forEach {
            assertEquals(it, parseRecapRef(it.id))
        }
    }

    @Test
    fun `friends and profile open in the same tab and come back`() {
        val opened = NavStacks().push(Tab.home, Route.Friends).push(Tab.home, Route.User("kostya"))

        assertEquals(Route.User("kostya"), opened.top(Tab.home).route)
        assertEquals(Route.Friends, opened.pop(Tab.home).top(Tab.home).route)
        assertEquals(Route.Home, opened.pop(Tab.home).pop(Tab.home).top(Tab.home).route)
    }

    @Test
    fun `friends and profile are not full screen and keep the nick through restore`() {
        assertFalse(Route.Friends.isFullScreen)
        assertFalse(Route.User("kostya").isFullScreen)

        val restored = NavStacks.decode(NavStacks().push(Tab.profile, Route.User("kostya")).encode())

        assertEquals(Route.User("kostya"), restored.top(Tab.profile).route)
    }

    @Test
    fun `messages, thread, community and group open in the same tab and come back`() {
        val opened = NavStacks()
            .push(Tab.home, Route.Community)
            .push(Tab.home, Route.Group("deep"))
        assertEquals(Route.Group("deep"), opened.top(Tab.home).route)
        assertEquals(Route.Community, opened.pop(Tab.home).top(Tab.home).route)

        val chain = NavStacks().push(Tab.home, Route.Friends).push(Tab.home, Route.Messages).push(Tab.home, Route.Thread("t_1"))
        assertEquals(Route.Messages, chain.pop(Tab.home).top(Tab.home).route)
        assertEquals(Route.Friends, chain.pop(Tab.home).pop(Tab.home).top(Tab.home).route)
    }

    @Test
    fun `chat routes are not full screen and keep their ids through restore`() {
        for (route in listOf(Route.Messages, Route.Thread("t_1"), Route.Community, Route.Group("deep"))) assertFalse(route.isFullScreen)

        val restored = NavStacks.decode(
            NavStacks().push(Tab.home, Route.Thread("t_1")).push(Tab.profile, Route.Group("deep")).encode(),
        )

        assertEquals(Route.Thread("t_1"), restored.top(Tab.home).route)
        assertEquals(Route.Group("deep"), restored.top(Tab.profile).route)
    }

    @Test
    fun `rooms screen opens on top of home and survives encode and decode`() {
        val stacks = NavStacks().push(Tab.home, Route.Rooms)

        assertEquals(Route.Rooms, NavStacks.decode(stacks.encode()).top(Tab.home).route)
        assertTrue(stacks.isNested(Tab.home))
    }

    @Test
    fun `second rooms push in a row keeps one rooms screen`() {
        val once = NavStacks().push(Tab.home, Route.Rooms)

        val twice = once.push(Tab.home, Route.Rooms)

        assertEquals(once, twice)
        assertEquals(1, twice.depth(Tab.home))
    }

    /** По одному образцу на каждый маршрут. Новый `Route` без образца здесь — красный тест `every route has a sample`. */
    private val samples: List<Route> = listOf(
        Route.Home, Route.Search, Route.Artist("sca:1", "Radiohead"), Route.Album("ymb:2", "OK Computer"), Route.Settings,
        Route.SettingsPage(SettingsEntry.Audio), Route.Services, Route.Library, Route.Liked, Route.Downloaded, Route.Storage, Route.Updates, Route.Update, Route.DailyCapsule,
        Route.Playlist("pl_1", "Дорога"), Route.SmartPlaylist("sm_1"), Route.ServicePlaylist("scpl:1", "Из сервиса"),
        Route.Import, Route.SharedList("abc123"), Route.Stats, Route.Taste, Route.Privacy, Route.AppIcon, Route.Subscription,
        Route.Friends, Route.User("kostya"), Route.Messages, Route.Thread("t_1"), Route.Community, Route.Rooms, Route.Group("public"),
        Route.Recap(RecapRef.month(2026, 3)),
    )

    @Test
    fun `every route has a sample`() {
        // kotlin-reflect в тестах нет: подклассы — это вложенные в Route классы, которые его реализуют
        val all = Route::class.java.declaredClasses.filter { Route::class.java.isAssignableFrom(it) }.toSet()

        assertEquals(all, samples.map { it.javaClass }.toSet(), "образцы и подклассы Route разошлись")
    }

    @Test
    fun `every route survives encode and decode in a stack`() {
        samples.forEach { route ->
            val stacks = NavStacks().push(Tab.search, route)

            val restored = NavStacks.decode(stacks.encode())

            assertEquals(stacks, restored, "маршрут ${route::class.simpleName} не пережил encode/decode (забыт @Serializable?)")
            assertEquals(route, restored.top(Tab.search).route)
        }
    }
}
