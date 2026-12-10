package com.folzy.sonar.core.export

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class PlaylistExportTest {
    private fun track(
        ref: String = "ym:42",
        title: String = "Song",
        artist: String = "Artist",
        durationMs: Int = 215_400,
        album: AlbumRef? = null,
        url: String? = null,
    ) = Track(ref = ref, title = title, artist = artist, durationMs = durationMs, album = album, url = url)

    // region Имя файла

    @Test
    fun fileNameReplacesForbiddenCharactersAndCollapsesSpaces() {
        assertEquals("a b c d", PlaylistExport.safeFileName("a<b>:c/\\d"))
        assertEquals("Мой микс 2026", PlaylistExport.safeFileName("  Мой   микс\t2026 "))
    }

    @Test
    fun fileNameTrimsDotsAndFallsBackWhenEmpty() {
        assertEquals("name", PlaylistExport.safeFileName("..name.."))
        assertEquals("Sonar", PlaylistExport.safeFileName("???"))
        assertEquals("Sonar", PlaylistExport.safeFileName(""))
        assertEquals("Sonar", PlaylistExport.safeFileName(" . . "))
    }

    @Test
    fun fileNamePrefixesWindowsDeviceNames() {
        assertEquals("_CON", PlaylistExport.safeFileName("CON"))
        assertEquals("_nul.txt", PlaylistExport.safeFileName("nul.txt"))
        assertEquals("_com1", PlaylistExport.safeFileName("com1"))
        assertEquals("console", PlaylistExport.safeFileName("console"))
    }

    @Test
    fun fileNameIsCutByUnicodeScalars() {
        val long = "я".repeat(150)
        assertEquals(100, PlaylistExport.safeFileName(long).length)
        // эмодзи — один scalar (два UTF-16 знака): режем по scalar, а не по знакам
        val emoji = "🎵".repeat(150)
        assertEquals(100, PlaylistExport.safeFileName(emoji).codePointCount(0, PlaylistExport.safeFileName(emoji).length))
    }

    @Test
    fun fileNameReplacesControlCharacters() {
        assertEquals("a b", PlaylistExport.safeFileName("a\u0000b"))
    }

    @Test
    fun fileNameAddsFormatExtension() {
        assertEquals("Любимые.m3u8", PlaylistExport.fileName(ExportFormat.M3u8, "Любимые"))
        assertEquals("a b.csv", PlaylistExport.fileName(ExportFormat.Csv, "a/b"))
        assertEquals("x.json", PlaylistExport.fileName(ExportFormat.Json, "x"))
    }

    // endregion

    // region Ссылки

    @Test
    fun webUrlUsesOwnLinkOnlyIfHttp() {
        assertEquals("https://x.y/z", PlaylistExport.trackWebUrl(track(ref = "sc:1", url = "https://x.y/z")))
        assertEquals("HTTP://x.y", PlaylistExport.trackWebUrl(track(ref = "sc:1", url = "HTTP://x.y")))
        assertNull(PlaylistExport.trackWebUrl(track(ref = "sc:1", url = "javascript:alert(1)")))
    }

    @Test
    fun webUrlByRegistryForEveryService() {
        assertEquals("https://music.yandex.ru/track/42", PlaylistExport.trackWebUrl(track(ref = "ym:42")))
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", PlaylistExport.trackWebUrl(track(ref = "yt:dQw4w9WgXcQ")))
        assertEquals("https://open.spotify.com/track/abc", PlaylistExport.trackWebUrl(track(ref = "sp:abc")))
        assertEquals("https://vk.com/audio1_2", PlaylistExport.trackWebUrl(track(ref = "vk:1_2")))
        assertNull(PlaylistExport.trackWebUrl(track(ref = "sc:1")))
        assertNull(PlaylistExport.trackWebUrl(track(ref = "local:file")))
    }

    @Test
    fun webUrlEncodesIdLikeEncodeUriComponent() {
        assertEquals("https://music.yandex.ru/track/1%3A2%20%D1%8F", PlaylistExport.trackWebUrl(track(ref = "ym:1:2 я")))
    }

    @Test
    fun webUrlIsNullForNonTrackOrEmptyRef() {
        assertNull(PlaylistExport.trackWebUrl(track(ref = "ympl:1:2")))
        assertNull(PlaylistExport.trackWebUrl(track(ref = "ym:")))
        assertNull(PlaylistExport.trackWebUrl(track(ref = "pl_abc")))
    }

    @Test
    fun serviceNameFromRegistry() {
        assertEquals("Яндекс Музыка", PlaylistExport.serviceName("ym:1"))
        assertEquals("", PlaylistExport.serviceName("pl_1"))
    }

    // endregion

    // region M3U8

    @Test
    fun m3u8HasHeaderExtinfAndLink() {
        val items = listOf(
            ExportItem(track(ref = "ym:42", title = "Song", artist = "Artist", durationMs = 215_400)),
            ExportItem(track(ref = "sc:7", title = "Solo", artist = "", durationMs = 0)),
        )

        val text = PlaylistExport.m3u8("Мой\nплейлист", items)

        assertEquals(
            "#EXTM3U\n#PLAYLIST:Мой плейлист\n" +
                "#EXTINF:215,Artist - Song\nhttps://music.yandex.ru/track/42\n" +
                "#EXTINF:-1,Solo\nsc:7\n",
            text,
        )
    }

    @Test
    fun m3u8RoundsSecondsHalfUp() {
        assertTrue(PlaylistExport.m3u8("x", listOf(ExportItem(track(durationMs = 1500)))).contains("#EXTINF:2,"))
        assertTrue(PlaylistExport.m3u8("x", listOf(ExportItem(track(durationMs = 1499)))).contains("#EXTINF:1,"))
    }

    @Test
    fun m3u8KeepsEachTrackOnTwoLines() {
        val text = PlaylistExport.m3u8("x", listOf(ExportItem(track(title = "A\r\nB", artist = "C\nD"))))

        assertEquals(4, text.trimEnd('\n').split('\n').size)
        assertTrue(text.contains("#EXTINF:215,C D - A B"))
    }

    // endregion

    // region CSV

    @Test
    fun csvStartsWithBomAndUsesCrlf() {
        val text = PlaylistExport.csv(listOf(ExportItem(track())))

        assertTrue(text.startsWith("﻿title,artist,album,duration,service,link,added\r\n"))
        assertTrue(text.endsWith("\r\n"))
        assertFalse(text.replace("\r\n", "").contains('\n'))
    }

    @Test
    fun csvRowHasSecondsServiceNameAndLink() {
        val item = ExportItem(track(album = AlbumRef("ymalb:1", "Album")), addedAt = 1_700_000_000_000)

        val row = PlaylistExport.csv(listOf(item)).removePrefix("﻿").split("\r\n")[1]

        assertEquals("Song,Artist,Album,215,Яндекс Музыка,https://music.yandex.ru/track/42,2023-11-14T22:13:20Z", row)
    }

    @Test
    fun csvUsesTranslatedServiceLabel() {
        val row = PlaylistExport.csv(listOf(ExportItem(track()))) { "Yandex Music" }.split("\r\n")[1]

        assertTrue(row.contains(",Yandex Music,"))
    }

    @Test
    fun csvQuotesCommasQuotesAndNewlines() {
        assertEquals("plain", PlaylistExport.csvCell("plain"))
        assertEquals("\"a,b\"", PlaylistExport.csvCell("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", PlaylistExport.csvCell("say \"hi\""))
        assertEquals("\"a\nb\"", PlaylistExport.csvCell("a\nb"))
        assertEquals("\"a\rb\"", PlaylistExport.csvCell("a\rb"))
    }

    @Test
    fun csvDefusesFormulasInUserText() {
        for (start in listOf("=1+1", "+1", "-1", "@SUM", "\tx", "\rx")) {
            assertTrue(PlaylistExport.csvCell(start, text = true).trim('"').startsWith("'"), start)
        }
        assertEquals("=1", PlaylistExport.csvCell("=1")) // ссылки и числа — не пользовательский текст
        assertEquals("a=1", PlaylistExport.csvCell("a=1", text = true))
    }

    @Test
    fun csvLeavesAddedEmptyWhenUnknown() {
        val row = PlaylistExport.csv(listOf(ExportItem(track(ref = "sc:1")))).split("\r\n")[1]

        assertTrue(row.endsWith(",SoundCloud,,"))
    }

    // endregion

    // region JSON

    @Test
    fun jsonIsArrayWithSortedKeysAndExplicitNulls() {
        val item = ExportItem(
            Track(
                ref = "ym:42", title = "Song", artist = "A", artists = listOf(ArtistRef("yma:1", "A")),
                album = AlbumRef("ymalb:1", "Al"), durationMs = 1000, url = "https://x/y/z", explicit = true,
                plays = 5, tags = "rock", loudness = -7.0,
            ),
            addedAt = 123,
        )

        val text = PlaylistExport.json(listOf(item))
        val row = (Json.parseToJsonElement(text) as JsonArray).single().jsonObject

        assertTrue(text.endsWith("]\n"))
        assertEquals(
            listOf("added_at", "album", "artist", "artists", "available", "cover_url", "duration_ms", "explicit", "ref", "title", "url"),
            row.keys.toList(),
        )
        assertEquals(JsonPrimitive(123), row["added_at"])
        assertEquals(JsonNull, row["cover_url"])
        assertTrue(row["explicit"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("avatar_url", "name", "ref"), row["artists"]!!.jsonArray.single().jsonObject.keys.toList())
        assertEquals(JsonNull, row["artists"]!!.jsonArray.single().jsonObject["avatar_url"])
        assertEquals(listOf("ref", "title"), (row["album"] as JsonObject).keys.toList())
        // поля клиента в файл не идут
        assertFalse(text.contains("plays") || text.contains("tags") || text.contains("loudness"))
    }

    @Test
    fun jsonDoesNotEscapeSlashesAndNullsAlbumAndAddedAt() {
        val text = PlaylistExport.json(listOf(ExportItem(track(url = "https://x/y"))))
        val row = (Json.parseToJsonElement(text) as JsonArray).single().jsonObject

        assertTrue(text.contains("https://x/y"))
        assertEquals(JsonNull, row["album"])
        assertEquals(JsonNull, row["added_at"])
    }

    @Test
    fun jsonOfEmptyListIsEmptyArray() {
        assertEquals("[]\n", PlaylistExport.json(emptyList()))
    }

    @Test
    fun textPicksFormat() {
        val items = listOf(ExportItem(track()))

        assertTrue(PlaylistExport.text(ExportFormat.M3u8, "n", items).startsWith("#EXTM3U"))
        assertTrue(PlaylistExport.text(ExportFormat.Csv, "n", items).startsWith("﻿title"))
        assertTrue(PlaylistExport.text(ExportFormat.Json, "n", items).startsWith("["))
        assertEquals(listOf("M3U8", "CSV", "JSON"), ExportFormat.entries.map { it.label })
    }

    // endregion
}
