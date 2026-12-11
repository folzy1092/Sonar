package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Музыка итогов в плеере: запомнить прежнее, сыграть трек итогов, вернуть на паузе. Как `beginRecap` / `endRecap` на iPhone.
class RecapSessionTest {
    private class FakeHost(var now: RecapSnapshot) : RecapHost {
        val calls = mutableListOf<String>()
        var level = 1f
        var loaded: RecapSnapshot? = null
        var autoplay: Boolean? = null

        override fun capture() = now

        override fun load(snapshot: RecapSnapshot, autoplay: Boolean) {
            calls += "load"
            loaded = snapshot
            this.autoplay = autoplay
            now = snapshot
        }

        override fun setVolume(volume: Float) {
            level = volume
        }

        override fun pause() {
            calls += "pause"
        }

        override fun endListening() {
            calls += "endListening"
        }
    }

    private fun track(ref: String) = Track(ref = ref, title = ref, artist = "a")

    private val playing = RecapSnapshot(
        tracks = listOf(track("sc:a"), track("sc:b"), track("sc:c")),
        order = listOf(0, 2, 1),
        pos = 1,
        context = "Sonar Mix",
        repeat = RepeatMode.All,
        shuffle = true,
        positionMs = 42_000,
    )
    private val silence = RecapSnapshot(emptyList(), emptyList(), 0, null, RepeatMode.Off, false, 0)

    @Test
    fun beginPlaysRecapTrackSilentlyAndEndsPreviousListening() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        assertTrue(session.isActive)
        assertEquals(0f, host.level)
        assertEquals(listOf("endListening", "load"), host.calls)
        val recap = host.loaded!!
        assertEquals(listOf("sc:top"), recap.tracks.map { it.ref })
        assertEquals("Итоги", recap.context)
        assertEquals(true, host.autoplay)
        assertEquals(RepeatMode.All, recap.repeat, "повтор и перемешивание остаются как были")
        assertTrue(recap.shuffle)
    }

    @Test
    fun ownRepeatSurvivesRecapAndReturnsAfterIt() {
        // захват отдаёт свой повтор человека (в комнате рабочий всегда Off — `ServiceRecapHost.capture` берёт `ownRepeat`)
        val host = FakeHost(playing.copy(repeat = RepeatMode.One))
        val session = RecapSession(host)

        session.begin(track("sc:top"), "Итоги")
        assertEquals(RepeatMode.One, host.loaded!!.repeat)

        session.end()
        assertEquals(RepeatMode.One, host.loaded!!.repeat)
    }

    @Test
    fun endRestoresPreviousQueueOnPauseAtTheSameSecondWithFullVolume() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        session.setGain(0.4f)
        assertEquals(0.4f, host.level)
        session.end()
        assertFalse(session.isActive)
        assertEquals(playing, host.loaded)
        assertEquals(false, host.autoplay)
        assertEquals(1f, host.level)
    }

    @Test
    fun secondBeginKeepsTheFirstSnapshotAndDoesNotEndListeningAgain() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        session.begin(track("sc:next"), "Итоги")
        assertEquals(1, host.calls.count { it == "endListening" })
        assertEquals(listOf("sc:next"), host.loaded!!.tracks.map { it.ref })
        session.end()
        assertEquals(playing, host.loaded, "вернулось то, что играло до первого вызова")
    }

    @Test
    fun endWithNothingPlayedBeforeJustPauses() {
        val host = FakeHost(silence)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        host.calls.clear()
        session.end()
        assertEquals(listOf("pause"), host.calls)
        assertEquals(1f, host.level)
    }

    @Test
    fun userStartingOwnQueueEndsRecapWithoutRestore() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        session.setGain(0.3f)
        session.takenOver()
        assertFalse(session.isActive)
        assertEquals(1f, host.level)
        host.calls.clear()
        session.end()
        assertTrue(host.calls.isEmpty(), "своё главнее: очередь пользователя не трогаем")
    }

    @Test
    fun gainIsClampedAndIgnoredOutsideRecap() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.setGain(0.5f)
        assertEquals(1f, host.level, "итогов нет — громкость не трогаем")
        session.begin(track("sc:top"), "Итоги")
        session.setGain(2f)
        assertEquals(1f, host.level)
        session.setGain(-1f)
        assertEquals(0f, host.level)
    }

    @Test
    fun takenOverClearsSnapshotSoNextRecapRemembersTheNewQueue() {
        val host = FakeHost(playing)
        val session = RecapSession(host)
        session.begin(track("sc:top"), "Итоги")
        session.takenOver()
        val own = playing.copy(pos = 0, positionMs = 5_000)
        host.now = own
        session.begin(track("sc:top"), "Итоги")
        session.end()
        assertEquals(own, host.loaded)
        assertNull(host.loaded?.tracks?.firstOrNull { it.ref == "sc:top" })
    }

    @Test
    fun snapshotWithBrokenPositionHasNoCurrent() {
        assertTrue(playing.hasCurrent)
        assertFalse(silence.hasCurrent)
        assertFalse(playing.copy(pos = 9).hasCurrent)
    }
}
