package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.ServiceError
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.*

class ApplePlaylistFileTest {
    private val plist = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>Library Persistent ID</key><string>DO-NOT-EXPORT</string>
<key>Tracks</key><dict>
<key>10</key><dict><key>Artist</key><string>Person A</string><key>Name</key><string>A &amp; B</string>
<key>Persistent ID</key><string>1234567890ABCDEF</string><key>Total Time</key><integer>10002</integer>
<key>Location</key><string>file:///PRIVATE/not-a-source</string></dict>
<key>11</key><dict><key>Artist</key><string>Person B</string><key>Name</key><string>Second</string></dict>
</dict><key>Playlists</key><array><dict>
<key>Name</key><string>My list</string><key>Playlist Items</key><array>
<dict><key>Track ID</key><integer>11</integer></dict><dict><key>Track ID</key><integer>10</integer></dict>
<dict><key>Track ID</key><integer>11</integer></dict></array></dict></array></dict></plist>"""
    private fun read(s: String) = ApplePlaylistFile.read(s.byteInputStream()).single()
    @Test fun vkListPreservesRepeatsAndIgnoresAudioFields() {
        val src = read("""{"provider":"vk","title":"List","tracks":[
            {"id":"-12_34","title":"Song","artist":"Artist","url":"https://example.invalid/audio"},
            {"id":"-12_34","title":"Song","artist":"Artist"}]}""")
        assertTrue(src.head.defaultKeepRepeats())
        assertEquals(listOf("catalog:vk-file:-12_34", "catalog:vk-file:-12_34"), src.tracks.map { it.ref })
        assertTrue(src.tracks.all { !it.available && it.url == null && !ImportMatcher.keepsOwn(it.ref) })
    }

    @Test fun deezerFileKeepsItsOwnIdentity() {
        val src = read("""{"provider":"deezer","title":"List","tracks":[
            {"id":"1234","title":"Song","artist":"Artist","preview":"https://example.invalid/preview"}]}""")
        assertTrue(src.head.defaultKeepRepeats())
        assertEquals("catalog:deezer-file:1234", src.tracks.single().ref)
        assertNull(src.tracks.single().url)
    }

    @Test fun appleDeclarationIsInertAndOnlyMetadataIsReadInPlaylistOrder() {
        val src = read(plist)
        assertEquals("My list", src.head.title)
        assertTrue(src.head.complete)
        assertEquals(listOf("Second","A & B","Second"), src.tracks.map { it.title })
        assertEquals("catalog:apple-file:1234567890ABCDEF", src.tracks[1].ref)
        assertEquals(10002, src.tracks[1].durationMs)
        assertTrue(src.tracks.all { !it.available && it.url == null && !ImportMatcher.keepsOwn(it.ref) })
        assertTrue(src.head.source.startsWith(ApplePlaylistFile.MARKER + ":"))
        assertFalse("PRIVATE" in src.toString()); assertFalse("DO-NOT-EXPORT" in src.toString())
        assertEquals(src, read(plist.replace("/PRIVATE/not-a-source", "/another/path")))
    }

    @Test fun modernAndLegacyApplePlistDeclarationsAreEquivalentAndInert() {
        val modern = read(plist)
        val legacy = read(plist.replace("-//Apple//DTD", "-//Apple Computer//DTD"))
        assertEquals(modern.head.source, legacy.head.source)
        assertEquals(modern, legacy)
        assertFailsWith<ServiceError> { read(plist.replace("-//Apple//DTD", "-//Apple Other//DTD")) }
        assertFailsWith<ServiceError> { read(plist.replace("-//Apple//DTD", "-//Apple Computer//DTD")
            .replace("PropertyList-1.0.dtd\">", "PropertyList-1.0.dtd\" [<!ENTITY x SYSTEM \"file:///never\">]>")) }
    }

    @Test fun fileRepeatsAreKeptByDefaultButUserCanRemoveThemAndOnlineImportsStayUnchanged() {
        val src = read(plist)
        val repeated = FakeImportBackend.yandex(1, "Person B", "Second")
        val another = FakeImportBackend.yandex(2, "Person A", "A & B", 10002)
        val steps = listOf(repeated, another, repeated).mapIndexed { index, track ->
            ImportStep(index, ImportStatus.Found, track)
        }
        val state = ImportState(src.head, src.tracks, steps)
        assertTrue(state.head.defaultKeepRepeats())
        assertEquals(listOf(repeated, another, repeated), state.rows(state.head.defaultKeepRepeats()).tracks)
        assertEquals(mapOf(2 to 0), state.rows(true).repeats)
        assertEquals(listOf(repeated, another), state.rows(false).tracks)
        for (other in listOf(null, src.head.copy(source = "https://music.apple.com/us/album/demo/991"),
            src.head.copy(source = "ym:playlist:1"), src.head.copy(source = ApplePlaylistFile.MARKER))) {
            assertFalse(other.defaultKeepRepeats())
            assertEquals(listOf(repeated, another), state.rows(other.defaultKeepRepeats()).tracks)
        }
    }

    @Test fun wrongOrMissingEntriesStayVisibleInTotalAndNeverInventTracks() {
        val src = read(plist.replace("<integer>10</integer>", "<integer>999</integer>"))
        assertFalse(src.head.complete); assertEquals(3, src.head.total); assertEquals(2, src.tracks.size)
        assertFailsWith<ServiceError> { read(plist.replace("<key>11</key>", "<key>10</key>")) }
    }

    @Test fun multipleListsOfferAnExplicitChoiceAndSkipSystemMasterAndEmptyFolders() {
        val more = """<dict><key>Name</key><string>Second list</string><key>Playlist Items</key>
            <array><dict><key>Track ID</key><integer>10</integer></dict></array></dict>"""
        val master = more.replace("<key>Name</key>", "<key>Master</key><true/><key>Name</key>")
        val xml = plist.replace("</dict></array></dict></plist>", "</dict>$more$master<dict></dict></array></dict></plist>")
        val lists = ApplePlaylistFile.read(xml.byteInputStream())
        assertEquals(listOf("My list", "Second list"), lists.map { it.head.title })
        assertEquals(listOf("A & B"), lists[1].tracks.map { it.title })
        val tooManyLists = plist.replace("</dict></array></dict></plist>", "</dict>" + more.repeat(100) + "</array></dict></plist>")
        assertEquals(ApplePlaylistFile.LIMIT, assertFailsWith<ServiceError> { read(tooManyLists) }.message)
    }

    @Test fun unknownDtdEntitiesDepthAndOversizeFailClosed() {
        val badDtd = plist.replace("http://www.apple.com/DTDs/PropertyList-1.0.dtd", "https://example.invalid/never-fetch")
        val nested = plist.replace("<key>Location</key><string>file:///PRIVATE/not-a-source</string>",
            "<key>Ignored</key>" + "<array>".repeat(30) + "</array>".repeat(30))
        val declaration = plist.indexOf("<!DOCTYPE")
        val internal = plist.substring(0, declaration) + """<!DOCTYPE plist [<!ENTITY x SYSTEM "file:///unused">]>""" +
            plist.substring(plist.indexOf("\n<plist")).replace("Second", "&x;")
        for (invalid in listOf(badDtd, nested, internal, plist.replace("</plist>", "</plist><plist/>"),
            plist.replace("<string>My list</string>", "<string>&unknown;</string>")))
            assertFailsWith<ServiceError> { read(invalid) }
        assertEquals(ApplePlaylistFile.LIMIT, assertFailsWith<ServiceError> {
            ApplePlaylistFile.read(ByteArray(ApplePlaylistFile.MAX_BYTES + 1).inputStream())
        }.message)
        val items = "<dict><key>Track ID</key><integer>11</integer></dict>"
        assertEquals(ApplePlaylistFile.LIMIT, assertFailsWith<ServiceError> {
            read(plist.replace(items, items.repeat(1001)))
        }.message)
    }

    @Test fun fileCanEnterTheRealMatchingScreenWithoutServerCatalogCall() = runBlocking {
        var requests = 0
        val backend = object : ImportBackend by FakeImportBackend() {
            override suspend fun catalog(link: com.folzy.sonar.core.providers.CatalogLink): ImportSource {
                requests++; error("The selected file must not be sent")
            }
        }
        val controller = PlaylistImporter(backend, this)
        controller.startFile { read(plist) }
        val p = withTimeout(3000) { controller.progress.first { !it.running && (it.state.head != null || it.error != null) } }
        assertNull(p.error); assertEquals(3, p.summary.checked); assertEquals(0, p.summary.matched); assertEquals(0, requests)
    }
}
