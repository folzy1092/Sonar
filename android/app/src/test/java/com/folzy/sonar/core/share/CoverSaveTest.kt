package com.folzy.sonar.core.share

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class CoverSaveTest {
    @Test
    fun noUrlOrNotHttpsHasNoCandidates() {
        assertEquals(emptyList(), CoverSave.candidates(null))
        assertEquals(emptyList(), CoverSave.candidates(""))
        assertEquals(emptyList(), CoverSave.candidates("   "))
        assertEquals(emptyList(), CoverSave.candidates("http://i1.sndcdn.com/artworks-1-t500x500.jpg"))
        assertEquals(emptyList(), CoverSave.candidates("file:///sdcard/cover.jpg"))
    }

    @Test
    fun unknownHostKeepsOnlyOriginal() {
        val url = "https://example.com/cover.jpg"
        assertEquals(listOf(url), CoverSave.candidates(url))
    }

    @Test
    fun soundcloudAsksOriginalFirst() {
        val src = "https://i1.sndcdn.com/artworks-abc-t500x500.jpg"
        assertEquals(listOf("https://i1.sndcdn.com/artworks-abc-original.jpg", src), CoverSave.candidates(src))
        val large = "https://i1.sndcdn.com/avatars-xyz-large.png?x=1"
        assertEquals("https://i1.sndcdn.com/avatars-xyz-original.png", CoverSave.candidates(large).first())
    }

    @Test
    fun soundcloudOriginalIsNotDuplicated() {
        val url = "https://i1.sndcdn.com/artworks-abc-original.jpg"
        assertEquals(listOf(url), CoverSave.candidates(url))
    }

    @Test
    fun yandexGoesTo1000() {
        val src = "https://avatars.yandex.net/get-music-content/123/abc/200x200"
        assertEquals("https://avatars.yandex.net/get-music-content/123/abc/1000x1000", CoverSave.candidates(src).first())
        val placeholder = "https://avatars.yandex.net/get-music-content/123/abc/%%"
        assertEquals("https://avatars.yandex.net/get-music-content/123/abc/1000x1000", CoverSave.candidates(placeholder).first())
    }

    @Test
    fun googleImagesGo1200() {
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w1200-h1200",
            CoverSave.candidates("https://lh3.googleusercontent.com/abc=w544-h544").first(),
        )
        assertEquals(
            "https://yt3.ggpht.com/abc=s1200-c",
            CoverSave.candidates("https://yt3.ggpht.com/abc=s88-c").first(),
        )
        assertEquals(
            "https://yt3.ggpht.com/abc=s1200",
            CoverSave.candidates("https://yt3.ggpht.com/abc=s88").first(),
        )
    }

    @Test
    fun youtubeThumbnailGoesToMaxres() {
        assertEquals(
            "https://i.ytimg.com/vi/ID/maxresdefault.jpg",
            CoverSave.candidates("https://i.ytimg.com/vi/ID/hqdefault.jpg").first(),
        )
    }

    @Test
    fun spotifyGoesToBiggestImage() {
        assertEquals(
            "https://i.scdn.co/image/ab67616d0000b273deadbeef",
            CoverSave.candidates("https://i.scdn.co/image/ab67616d00004851deadbeef").first(),
        )
        assertEquals(
            "https://i.scdn.co/image/ab6761610000e5ebdeadbeef",
            CoverSave.candidates("https://i.scdn.co/image/ab67616100005174deadbeef").first(),
        )
    }

    @Test
    fun imageKindIsDetectedByBytes() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val webp = "RIFF....WEBPVP8 ".toByteArray()
        val heic = "....ftypheic....".toByteArray()
        assertEquals(CoverSave.Kind.Jpeg, CoverSave.Kind.of(jpeg))
        assertEquals(CoverSave.Kind.Png, CoverSave.Kind.of(png))
        assertEquals(CoverSave.Kind.Webp, CoverSave.Kind.of(webp))
        assertEquals(CoverSave.Kind.Heif, CoverSave.Kind.of(heic))
        assertEquals("jpg", CoverSave.Kind.Jpeg.extension)
        assertEquals("image/png", CoverSave.Kind.Png.mime)
    }

    @Test
    fun htmlAndEmptyAreNotImages() {
        assertFalse(CoverSave.isImage("<html>404 Not Found</html>".toByteArray()))
        assertFalse(CoverSave.isImage(ByteArray(0)))
        assertNull(CoverSave.Kind.of(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertTrue(CoverSave.isImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
    }
}
