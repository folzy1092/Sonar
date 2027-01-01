package com.folzy.sonar.features.player

import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.LyricWord
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LyricsPaneLogicTest {
    private val lines = listOf(
        LyricLine(0, 10.0, 14.0, "Первая", emptyList()),
        LyricLine(1, 14.0, 18.0, "Вторая строка", emptyList()),
        LyricLine(2, 18.0, 20.0, "", emptyList()),
        LyricLine(3, 20.0, 24.0, "Третья", emptyList()),
    )
    private val synced = Lyrics.build(lines, synced = true, source = "lrclib")
    private val plain = Lyrics.build(lines, synced = false, source = "Genius")

    @Test
    fun initialSeekUsesTargetBeforeReadyAndPromotedDeckStartsAtActualLine() {
        var now = 4.0
        val waiting = PlaybackState(isLoading = true, isPlaying = true, durationMs = 60_000, positionMs = 14_700)
        val clock = LyricsTimeline { now }
        clock.update(waiting.lyricSample(1.3) { error("Previous decoder") })
        now += 0.2
        assertEquals(14.7, clock.read(), 0.0001)
        assertEquals(2, LyricsPaneLogic.firstVisible(synced, clock.read(), 0.0))
        val promoted = PlaybackState(isPlaying = true, positionMs = 0, durationMs = 60_000)
        clock.update(promoted.lyricSample(0.7) { 20_300 })
        assertEquals(20.3, clock.read(), 0.0001)
        assertEquals(4, LyricsPaneLogic.firstVisible(synced, clock.read(), 0.0))
        assertEquals(3, LyricsPaneLogic.firstVisible(synced, clock.read(), -1.0))
        assertEquals(0, LyricsPaneLogic.firstVisible(plain, clock.read(), 0.0))
        now += 0.4
        assertEquals(20.58, clock.read(), 0.0001)
        clock.update(promoted.lyricSample(1.3) { 20_580 })
        now += 0.4
        assertEquals(21.1, clock.read(), 0.0001)
        clock.update(promoted.copy(isPlaying = false, positionMs = 9_000).lyricSample(1.3) { error("Paused") })
        now += 2.0
        assertEquals(9.0, clock.read())
        assertEquals(0, LyricsPaneLogic.firstVisible(synced, clock.read(), 0.0))
    }

    @Test
    fun voiceUsesMarkupRegardlessOfLanguageAndFontKeepsReadableRange() {
        val line = lines.first().copy(text = "العربية 123 日本語")
        assertFalse(LyricsPaneLogic.reply(line))
        assertTrue(LyricsPaneLogic.reply(line.copy(agent = "v2")))
        assertTrue(LyricsPaneLogic.reply(line.copy(isBackground = true)))
        assertFalse(LyricsPaneLogic.reply(line.copy(agent = "v1", isBackground = true)))
        assertEquals(25f, LyricsPaneLogic.fontSize(210f))
        assertEquals(32f, LyricsPaneLogic.fontSize(330f))
        assertEquals(38f, LyricsPaneLogic.fontSize(900f))
    }

    @Test
    fun simultaneousVoicesAnchorFirstAndHighlightAllMarkedRows() {
        val parts = Lyrics.build(listOf(
            lines[0].copy(agent = "v1"), lines[0].copy(agent = "v2"),
            lines[0].copy(isBackground = true), lines[1],
        ), synced = true, source = "studio")
        val anchor = LyricsPaneLogic.activeLine(parts, 13.5, 0.0)
        assertEquals(0, anchor)
        assertEquals(listOf(true, true, true, false), parts.lines.map {
            LyricsPaneLogic.samePartTime(it, parts.lines[0])
        })
        assertEquals(3, LyricsPaneLogic.activeLine(parts, 14.0, 0.0))
    }

    @Test
    fun activeLineCountsOffsetAsEarlierText() {
        assertNull(LyricsPaneLogic.activeLine(synced, 9.0, 0.0))
        assertEquals(0, LyricsPaneLogic.activeLine(synced, 13.5, 0.0))
        // +1 с: текст раньше, вторая строка наступает на секунду раньше
        assertEquals(1, LyricsPaneLogic.activeLine(synced, 13.5, 1.0))
        assertEquals(0, LyricsPaneLogic.activeLine(synced, 14.5, -1.0))
    }

    @Test
    fun plainTextHasNoActiveLine() {
        assertNull(LyricsPaneLogic.activeLine(plain, 15.0, 0.0))
    }

    @Test
    fun deltaBeforeFirstLineCountsFromIt() {
        assertEquals(1, LyricsPaneLogic.delta(0, null, synced = true))
        assertEquals(3, LyricsPaneLogic.delta(2, null, synced = true))
        assertEquals(-1, LyricsPaneLogic.delta(0, 1, synced = true))
        assertEquals(0, LyricsPaneLogic.delta(5, null, synced = false))
    }

    @Test
    fun listIndexSkipsIntroSlot() {
        assertEquals(3, LyricsPaneLogic.listIndex(3, hasIntro = false))
        assertEquals(4, LyricsPaneLogic.listIndex(3, hasIntro = true))
    }

    @Test
    fun seekTargetPutsClockJustPastLineStartWithOffset() {
        assertEquals(14_010L, LyricsPaneLogic.seekTargetMs(lines[1], 0.0))
        // с +0.5 с позиция плеера на полсекунды раньше: позиция + сдвиг = начало строки
        assertEquals(13_510L, LyricsPaneLogic.seekTargetMs(lines[1], 0.5))
        assertEquals(14_510L, LyricsPaneLogic.seekTargetMs(lines[1], -0.5))
    }

    @Test
    fun seekTargetNeverNegative() {
        assertEquals(0L, LyricsPaneLogic.seekTargetMs(LyricLine(0, 0.2, 3.0, "x", emptyList()), 2.0))
    }

    @Test
    fun seekTargetLandsOnTappedLineForAnyOffset() {
        for (offset in listOf(-2.0, -0.25, 0.0, 0.01, 1.5)) {
            val target = LyricsPaneLogic.seekTargetMs(lines[3], offset)
            assertEquals(3, LyricsPaneLogic.activeLine(synced, target / 1000.0, offset))
        }
    }

    @Test
    fun lineAlphaFollowsDistanceFromCurrent() {
        assertEquals(1f, LyricsPaneLogic.lineAlpha(0, synced = true))
        assertEquals(0.58f, LyricsPaneLogic.lineAlpha(1, synced = true))
        assertEquals(0.4f, LyricsPaneLogic.lineAlpha(2, synced = true))
        assertEquals(0.42f, LyricsPaneLogic.lineAlpha(-1, synced = true))
        assertEquals(0.3f, LyricsPaneLogic.lineAlpha(-2, synced = true))
        assertEquals(0.16f, LyricsPaneLogic.lineAlpha(-30, synced = true))
        assertEquals(0.18f, LyricsPaneLogic.lineAlpha(30, synced = true))
        assertEquals(0.85f, LyricsPaneLogic.lineAlpha(0, synced = false))
    }

    @Test
    fun lineLookScalesAndBlursByDistance() {
        val now = LyricsPaneLogic.lineLook(0, synced = true)
        assertEquals(1.05f, now.scale)
        assertEquals(0f, now.blur)
        val far = LyricsPaneLogic.lineLook(4, synced = true)
        assertEquals(0.82f, far.scale)
        assertEquals(7f, far.blur)
        val next = LyricsPaneLogic.lineLook(1, synced = true)
        assertEquals(0.95f, next.scale)
        assertEquals(2.5f, next.blur)
        assertEquals(LyricsLineLook(0.85f, 1f, 0f), LyricsPaneLogic.lineLook(0, synced = false))
    }

    @Test
    fun karaokeWithoutWordTimesFillsByLength() {
        val line = LyricLine(0, 10.0, 14.0, "раз два", emptyList())
        val before = LyricsPaneLogic.karaoke(line, 9.0, wordSynced = false)
        assertEquals(listOf("раз ", "два"), before.map { it.text })
        assertTrue(before.all { it.alpha == 0.38f })
        val after = LyricsPaneLogic.karaoke(line, 15.0, wordSynced = false)
        assertTrue(after.all { it.alpha == 1f })
        // слова делят длину строки поровну (по 2 с): в 12 с первое спето, второе ещё нет
        val middle = LyricsPaneLogic.karaoke(line, 12.0, wordSynced = false)
        assertEquals(1f, middle[0].alpha)
        assertEquals(0.38f, middle[1].alpha)
    }

    @Test
    fun karaokeUsesRealWordTimes() {
        val words = listOf(LyricWord(10.0, 11.0, "Ой"), LyricWord(11.0, 12.0, "ты", spaceAfter = false))
        val line = LyricLine(0, 10.0, 12.0, "Ой ты", words)
        val half = LyricsPaneLogic.karaoke(line, 10.5, wordSynced = true)
        assertEquals(listOf("Ой ", "ты"), half.map { it.text })
        assertEquals(0.38f + 0.62f * 0.5f, half[0].alpha, 0.001f)
        assertEquals(0.38f, half[1].alpha)
    }

    @Test
    fun offsetLabelIsSignedMillisecondsWithoutUnit() {
        assertEquals("0", LyricsPaneLogic.offsetLabel(0.0))
        assertEquals("+250", LyricsPaneLogic.offsetLabel(0.25))
        assertEquals("−1000", LyricsPaneLogic.offsetLabel(-1.0))
        assertEquals("+10", LyricsPaneLogic.offsetLabel(0.01))
    }

    @Test
    fun rulerLabelsAreWholeSeconds() {
        assertEquals("0", LyricsPaneLogic.rulerSecondsLabel(0.0))
        assertEquals("+1", LyricsPaneLogic.rulerSecondsLabel(1.0))
        assertEquals("−2", LyricsPaneLogic.rulerSecondsLabel(-2.0))
    }

    @Test
    fun nudgeStepsByHundredMillisAndStopsAtRulerEnds() {
        assertEquals(0.1, LyricsPaneLogic.nudgedOffset(0.0, 1))
        assertEquals(-0.3, LyricsPaneLogic.nudgedOffset(-0.2, -1))
        assertEquals(2.0, LyricsPaneLogic.nudgedOffset(1.95, 1))
        assertEquals(-2.0, LyricsPaneLogic.nudgedOffset(-2.0, -1))
        // дробный сдвиг не копит ошибку
        var value = 0.0
        repeat(7) { value = LyricsPaneLogic.nudgedOffset(value, 1) }
        assertEquals(0.7, value)
    }

    @Test
    fun resetShownOnlyForNonZeroOffset() {
        assertFalse(LyricsPaneLogic.canReset(0.0))
        assertFalse(LyricsPaneLogic.canReset(0.0004))
        assertTrue(LyricsPaneLogic.canReset(-0.01))
    }

    @Test
    fun manualReadingSuspendsFollowingUntilIdle() {
        val reading = LyricsReading(manual = true)
        assertFalse(reading.following)
        assertFalse(reading.copy(query = "").following)
        assertFalse(LyricsReading(selecting = true).following)
        assertFalse(LyricsReading(query = "слово").following)
        assertTrue(reading.copy(manual = false).following)
    }

    @Test
    fun timelineRunsBetweenTicksAndFollowsPlayer() {
        var now = 100.0
        val timeline = LyricsTimeline { now }
        timeline.update(10_000, 200_000, playing = true, rate = 1.0)
        now += 0.4
        assertEquals(10.4, timeline.read(), 0.001)
        // тик плеера почти совпал с часами — часы не дёргаются
        timeline.update(10_450, 200_000, playing = true, rate = 1.0)
        assertEquals(10.4, timeline.read(), 0.06)
    }

    @Test
    fun lateSampleDoesNotSendLyricsBackToPauseRow() {
        var now = 0.0
        val timeline = LyricsTimeline { now }
        val playing = PlaybackState(isPlaying = true, positionMs = 19_900, durationMs = 60_000)
        timeline.update(playing.lyricSample(1.0) { null })
        now = 0.5
        assertEquals(3, LyricsPaneLogic.activeLine(synced, timeline.read(), 0.0))

        val late = playing.copy(positionMs = 19_980)
        timeline.update(late.lyricSample(1.0) { null })
        assertEquals(3, LyricsPaneLogic.activeLine(synced, timeline.read(), 0.0))

        timeline.update(late.copy(waitingForAudio = true).lyricSample(1.0) { error("Buffering") })
        now = 1.0
        assertEquals(20.4, timeline.read(), 0.001)
        timeline.update(late.copy(audioSuppressed = true).lyricSample(1.0) { error("Audio focus lost") })
        now = 2.0
        assertEquals(20.4, timeline.read(), 0.001)
        val seek = late.copy(positionMs = 19_970, lyricsSeekRevision = 1)
        timeline.update(seek.lyricSample(1.0) { null })
        assertEquals(2, LyricsPaneLogic.activeLine(synced, timeline.read(), 0.0))

        val parked = seek.copy(fromSnapshot = true, positionMs = 20_050)
        timeline.update(parked.lyricSample(1.0) { error("Restored without decoder") })
        assertEquals(3, LyricsPaneLogic.activeLine(synced, timeline.read(), 0.0))
        val parkedSeek = parked.copy(positionMs = 19_990, lyricsSeekRevision = 2)
        timeline.update(parkedSeek.lyricSample(1.0) { error("Restored without decoder") })
        assertEquals(2, LyricsPaneLogic.activeLine(synced, timeline.read(), 0.0))
    }

    @Test
    fun timelineRewindsWhenUserSeeksBackWhilePlaying() {
        var now = 0.0
        val timeline = LyricsTimeline { now }
        timeline.update(60_000, 200_000, playing = true, rate = 1.0)
        now += 0.5
        timeline.update(60_500, 200_000, playing = true, rate = 1.0)
        timeline.update(20_000, 200_000, playing = true, rate = 1.0)
        assertEquals(20.0, timeline.read(), 0.01)
        now += 1.0
        assertEquals(21.0, timeline.read(), 0.01)
    }

    @Test
    fun timelineStandsStillOnPause() {
        var now = 0.0
        val timeline = LyricsTimeline { now }
        timeline.update(30_000, 200_000, playing = false, rate = 1.0)
        now += 5.0
        assertEquals(30.0, timeline.read(), 0.001)
        timeline.update(12_000, 200_000, playing = false, rate = 1.0)
        assertEquals(12.0, timeline.read(), 0.001)
    }

    @Test
    fun ownSeekMovesClockImmediately() {
        var now = 0.0
        val timeline = LyricsTimeline { now }
        timeline.update(40_000, 200_000, playing = true, rate = 1.0)
        timeline.seek(14_010)
        now += 0.5
        assertEquals(14.51, timeline.read(), 0.01)
    }

    @Test
    fun timelineSpeedsUpWithRate() {
        var now = 0.0
        val timeline = LyricsTimeline { now }
        timeline.update(10_000, 200_000, playing = true, rate = 1.0)
        timeline.update(10_000, 200_000, playing = true, rate = 2.0)
        now += 1.0
        assertEquals(12.0, timeline.read(), 0.01)
    }
}
