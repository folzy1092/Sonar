package com.folzy.sonar.features.player

import androidx.compose.ui.graphics.toArgb
import com.folzy.sonar.core.stats.CoverAccent
import com.folzy.sonar.core.stats.Oklch
import com.folzy.sonar.core.stats.RecapColors
import com.folzy.sonar.core.stats.Rgb
import coil3.request.CachePolicy
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class PlayerCoverPaletteTest {
    private val warm = Rgb(72, 20, 23)
    private val cold = Rgb(20, 72, 69)
    private val neutral = Rgb(46, 46, 46)

    @Test fun equalClusterSeedsDoNotHideTwoColoredFields() {
        // Те же 64×64 и цвета, что в cover-neutral.test.ts. На всех пяти шагах серые разделители.
        val striped = IntArray(64 * 64) { i ->
            val x = i % 64
            when {
                x == 0 || x == 63 || x % 13 == 12 -> neutral
                i < 2048 -> warm
                else -> cold
            }.argb
        }
        for (order in listOf(striped, striped.reversedArray())) {
            val accent = CoverAccent.pick(order)
            assertTrue(accent == warm || accent == cold, "потеря цветного поля: $accent")
        }
    }

    @Test fun sparseLogoOnGrayAndTransparentNoiseDoNotRecolorThePlayer() {
        val logo = Rgb(248, 10, 138)
        val pixels = IntArray(1000) { i -> when {
            i < 92 -> neutral.argb
            i < 100 -> logo.argb
            else -> 0x00ff00ff
        } }
        assertNull(CoverAccent.pick(pixels))
        assertNull(CoverAccent.forPlayer(pixels))
        assertEquals(logo, CoverAccent.pick(IntArray(1000) { if (it < 80) logo.argb else 0x00ff00ff }))
    }

    @Test fun confirmedDarkFieldsKeepTheirHueEvenAtLowAbsoluteChroma() {
        for (field in listOf(Rgb(42, 29, 33), Rgb(15, 26, 34))) {
            val accent = CoverAccent.forPlayer(IntArray(100) { field.argb })
            assertEquals(field, accent)
            val hue = Oklch.of(field).h
            for (light in listOf(false, true)) for (role in PlayerSurfaceRole.entries) {
                val actual = PlayerCoverPalette.from(accent, light)[role]
                val difference = kotlin.math.abs(Oklch.of(actual).h - hue)
                assertTrue(minOf(difference, 360 - difference) < 6.0, "$field → $actual, $role")
                assertTrue(PlayerSurfacePolicy.contrast(actual, PlayerSurfacePolicy.secondaryInk(light)) >= 4.5)
            }
        }
        assertNull(CoverAccent.forPlayer(IntArray(100) { if (it < 8) Rgb(42, 29, 33).argb else neutral.argb }))
        assertNull(CoverAccent.forPlayer(IntArray(100) { Rgb(22, 23, 28).argb }))
        assertNull(CoverAccent.pick(IntArray(100) { Rgb(15, 26, 34).argb }))
    }

    @Test fun emptyInvisibleBlackWhiteOrInvalidSourcesUseTheSameReadableFallback() {
        for (pixel in listOf(0, 0x80ff00ff.toInt(), 0xff000000.toInt(), 0xffffffff.toInt())) {
            assertNull(CoverAccent.pick(IntArray(48 * 48) { pixel }))
            assertNull(CoverAccent.forPlayer(IntArray(48 * 48) { pixel }))
        }
        assertNull(CoverAccent.pick(IntArray(0)))
        for (invalid in listOf(Rgb(Double.NaN, 0.0, 80.0), Rgb(12, 256, 22), Rgb(-1, 95, 225))) {
            for (light in listOf(false, true)) for (role in PlayerSurfaceRole.entries) {
                assertEquals(PlayerSurfacePolicy.tint(null, role, light), PlayerSurfacePolicy.tint(invalid, role, light))
            }
            assertEquals(RecapColors.from(null), RecapColors.from(invalid))
        }
    }

    @Test fun tenRapidSkipsAndReturningToSameUrlRejectOlderResponses() = runBlocking {
        val samples = PlayerCoverSamples<Rgb>()
        val requests = (0..10).map { i ->
            PlayerCoverRequest("https://example.invalid/${i % 5}", null, offline = false)
        }
        val responses = requests.map { CompletableDeferred<Rgb>() }
        val jobs = requests.mapIndexed { i, request ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                samples.update(request) { _, _ -> responses[i].await() }
            }
        }
        val last = requests.last()
        responses.last().complete(cold)
        jobs.last().join()
        assertEquals(cold, samples.current(last))
        for (i in 9 downTo 0) {
            responses[i].complete(warm)
            jobs[i].join()
            assertNull(samples.current(requests[i]))
            assertEquals(cold, samples.current(last))
        }
        // Следующая композиция уже показывает новую строку, её эффект ещё не запущен.
        assertNull(samples.current(PlayerCoverRequest("https://example.invalid/0", null, false)))
    }

    @Test fun cancellationAndFailureKeepFallbackAndDoNotPreventFreshSample() = runBlocking {
        val samples = PlayerCoverSamples<Rgb>()
        val request = PlayerCoverRequest("https://example.invalid/a", null, false)
        val response = CompletableDeferred<Rgb>()
        val late = launch(start = CoroutineStart.UNDISPATCHED) {
            samples.update(request) { _, _ -> withContext(NonCancellable) { response.await() } }
        }
        late.cancel()
        response.complete(cold)
        late.join()
        assertNull(samples.current(request))
        samples.update(request) { _, _ -> throw java.io.IOException("fixture") }
        assertNull(samples.current(request))
        samples.update(request) { _, _ -> warm }
        assertEquals(warm, samples.current(request))
    }

    @Test fun offlineUsesLocalFileOrImageCacheWithNoNetwork() = runBlocking {
        val samples = PlayerCoverSamples<Rgb>()
        val url = "https://example.invalid/a"
        val file = File("fixture.jpg")
        for (local in listOf(file, null)) {
            val request = PlayerCoverRequest(url, local, true)
            samples.update(request) { source, network ->
                assertEquals(local ?: url, source)
                assertEquals(CachePolicy.DISABLED, network)
                cold
            }
            assertEquals(cold, samples.current(request))
        }
        val none = PlayerCoverRequest(" ", null, true)
        samples.update(none) { _, _ -> throw AssertionError("пустая обложка не требует запроса") }
        assertNull(samples.current(none))
        assertEquals(CachePolicy.ENABLED, PlayerCoverRequest(url, null, false).network)
    }

    @Test fun tintsAreContinuousAndKeepSecondaryTextReadableAcrossTransitions() {
        val accents = listOf(cold, warm, Rgb(0, 255, 0), Rgb(248, 190, 250), Rgb(255, 255, 0),
            Rgb(0, 0, 0), Rgb(255, 255, 255), null)
        for (light in listOf(false, true)) {
            val secondary = if (light) Rgb(53, 53, 53) else Rgb(206, 206, 206)
            var displayed = PlayerCoverPalette.from(null, light)
            for (accent in accents) {
                val target = PlayerCoverPalette.from(accent, light)
                assertEquals(displayed, displayed.towards(target, 0f))
                assertEquals(target, displayed.towards(target, 1f))
                for (frame in 0..16) {
                    val palette = displayed.towards(target, frame / 16f)
                    for (role in PlayerSurfaceRole.entries) {
                        val actual = Rgb.ofPixel(palette[role].argb)
                        assertTrue(PlayerSurfacePolicy.contrast(actual, secondary) >= 4.5, "$role $accent / $frame")
                    }
                }
                displayed = displayed.towards(target, 0.375f)
            }
        }
    }

    @Test fun queueTimeStaysReadableWithTheActualRowInk() = checkQueueLabels(history = false)

    @Test fun historyDimsTheCoverWithoutFadingTheArtist() = checkQueueLabels(history = true)

    private fun checkQueueLabels(history: Boolean) {
        for (light in listOf(false, true)) {
            val row = queueRowColors(light, history)
            assertEquals(if (history) 0.55f else 1f, row.coverAlpha)
            for (accent in listOf(null, warm, cold, Rgb(240, 224, 42), Rgb(68, 255, 245))) {
                val tint = PlayerCoverPalette.from(accent, light)[PlayerSurfaceRole.Queue]
                val background = Rgb.ofPixel(tint.argb)
                for (ink in listOf(row.secondary, row.duration)) {
                    val foreground = Rgb.ofPixel(ink.toArgb())
                    val effective = PlayerSurfacePolicy.mix(background, foreground, ink.alpha.toDouble())
                    val ratio = PlayerSurfacePolicy.contrast(background, effective)
                    assertTrue(ratio >= 4.5, "$ratio при $background / $ink, история $history")
                }
            }
        }
    }

    @Test fun blurIgnoresTheSameAlphaCutoffAndKeepsGlassLegible() {
        val n = PlayerSurfacePolicy.SIDE * PlayerSurfacePolicy.SIDE
        for (light in listOf(false, true)) {
            val secondary = if (light) Rgb(53, 53, 53) else Rgb(206, 206, 206)
            val empty = PlayerSurfacePolicy.blurredArtwork(IntArray(n), null, light)
            val hidden = PlayerSurfacePolicy.blurredArtwork(IntArray(n) { 0x80ff00ff.toInt() }, null, light)
            assertTrue(empty.contentEquals(hidden))
            for (pixel in listOf(0, 0xff000000.toInt(), 0xffffffff.toInt(), 0xff99ff44.toInt())) {
                val px = IntArray(n) { pixel }
                val accent = CoverAccent.forPlayer(px)
                val art = Rgb.ofPixel(PlayerSurfacePolicy.blurredArtwork(px, accent, light).first())
                for (role in PlayerSurfaceRole.entries) {
                    val target = PlayerSurfacePolicy.tint(accent, role, light)
                    for (alpha in listOf(0.05, 0.35, 1.0)) {
                        val result = Rgb.ofPixel(PlayerSurfacePolicy.mix(art, target, alpha).argb)
                        assertTrue(PlayerSurfacePolicy.contrast(result, secondary) >= 4.5)
                    }
                }
            }
        }
    }
}
