package com.folzy.sonar.core.providers

import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineGuard
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test

/** Куски и `Range` для googlevideo — те же случаи, что `GVideoTests` на iPhone и `gvideo.rs` на ПК. */
class GVideoTest {
    private val mb = 1024L * 1024

    @Test
    fun recognizesOnlyHttpsGoogleVideoHosts() {
        assertTrue(GVideo.isGVideo("https://rr1---sn-abc.googlevideo.com/videoplayback?id=1"))
        assertFalse(GVideo.isGVideo("http://rr1---sn-abc.googlevideo.com/videoplayback"))
        assertFalse(GVideo.isGVideo("https://googlevideo.com.evil.example/videoplayback"))
        assertFalse(GVideo.isGVideo("https://example.com/a.m4a"))
        assertFalse(GVideo.isGVideo("не адрес"))
    }

    @Test
    fun contentLengthComesFromClen() {
        assertEquals(3_456_789L, GVideo.contentLength("https://a.googlevideo.com/videoplayback?clen=3456789&mime=audio"))
        assertNull(GVideo.contentLength("https://a.googlevideo.com/videoplayback?mime=audio"))
        assertNull(GVideo.contentLength("https://a.googlevideo.com/videoplayback?clen=abc"))
        assertNull(GVideo.contentLength("https://a.googlevideo.com/videoplayback?clen=0"))
    }

    @Test
    fun spansCoverFileWithoutGaps() {
        assertEquals(listOf(0L..99L), GVideo.spans(100, 8 * mb))
        assertEquals(listOf(0L..3L, 4L..7L, 8L..9L), GVideo.spans(10, 4))
        assertEquals(listOf(0L..4L, 5L..9L), GVideo.spans(10, 5))
        assertTrue(GVideo.spans(0).isEmpty())
        val spans = GVideo.spans(20 * mb)
        assertEquals(3, spans.size)
        assertEquals(20 * mb, spans.sumOf { GVideo.length(it) })
        assertEquals("bytes=0-${8 * mb - 1}", GVideo.rangeHeader(spans[0]))
        assertEquals("bytes=${16 * mb}-${20 * mb - 1}", GVideo.rangeHeader(spans[2]))
    }

    @Test
    fun interceptorAddsRangeOnlyWhereMissingOnGoogleVideo() {
        val seen = mutableListOf<String?>()
        val terminal = okhttp3.Interceptor { chain ->
            seen += chain.request().header("Range")
            okhttp3.Response.Builder()
                .request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(206).message("OK")
                .body(okhttp3.ResponseBody.create(null, ByteArray(0))).build()
        }
        val client = OkHttpClient.Builder().addInterceptor(GVideo.RangeInterceptor).addInterceptor(terminal).build()

        client.newCall(Request.Builder().url("https://a.googlevideo.com/videoplayback").build()).execute().close()
        client.newCall(Request.Builder().url("https://a.googlevideo.com/videoplayback").header("Range", "bytes=5-9").build()).execute().close()
        client.newCall(Request.Builder().url("https://example.com/a.m4a").build()).execute().close()

        assertEquals(listOf<String?>("bytes=0-", "bytes=5-9", null), seen)
    }

    @Test
    fun rangeClientKeepsBaseInterceptorsFirst() {
        val base = Http.client

        val client = GVideo.rangeClient(base)

        assertEquals(base.interceptors + GVideo.RangeInterceptor, client.interceptors)
        assertEquals(OfflineGuard, client.interceptors.first(), "сторож офлайна остаётся первым")
    }
}
