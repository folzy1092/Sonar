import unittest
import studio_watch


class WatchTest(unittest.TestCase):
    def test_aggregate_session_without_metadata(self):
        gfx = "Total frames rendered: 148\nJanky frames: 3 (2%)\n50th percentile: 12ms\n95th percentile: 23ms"
        mem = "TOTAL PSS: 23000    TOTAL RSS: 42000"
        sessions = """
            package=other
            active=true
            state=PlaybackState {state=PLAYING(3), position=98765}
            package=com.folzy.sonar
            active=true
            state=PlaybackState {state=PAUSED(2), position=1225, buffered position=2305, speed=0.0, updated=98756}
            metadata: description=Name
            package=com.folzy.sonar.other
            state=PlaybackState {state=NONE(0), position=0}
        """
        stats = studio_watch.sample(gfx, mem, sessions)
        self.assertEqual([dict(state="PAUSED", active=True, position_ms=1225, speed=0.0, updated_elapsed_ms=98756)], stats["sessions"])
        self.assertEqual(23, stats["frame_p95_ms"])
        self.assertEqual(3, stats["janky_frames"])
        self.assertEqual(23000, stats["pss_kb"])
        self.assertNotIn('Name', str(stats))

    def test_playing_at_speed(self):
        media = "package=com.folzy.sonar\nstate=PlaybackState {state=PLAYING(3), speed=1.25}"
        session, = studio_watch.sample("", "", media)['sessions']
        self.assertEqual(session['speed'], 1.25)
        self.assertIsNone(session['updated_elapsed_ms'])

    def test_android_8_numeric_state_and_pss(self):
        media = "package=com.folzy.sonar\nstate=PlaybackState {state=2, position=7544, speed=0.0}"
        memory = "    TOTAL:   100301       TOTAL SWAP PSS:        0"
        stats = studio_watch.sample("", memory, media)
        self.assertEqual("PAUSED", stats["sessions"][0]["state"])
        self.assertEqual(100301, stats["pss_kb"])
        self.assertIsNone(stats["rss_kb"])
        playing, = studio_watch.sample("", "", media.replace("=2,", "=3,"))["sessions"]
        self.assertEqual("PLAYING", playing["state"])

    def test_missing_measurement_is_not_zero(self):
        stats = studio_watch.sample("", "", "  package=")
        self.assertIsNone(stats['pss_kb'])
        self.assertIsNone(stats['janky_frames'])
        self.assertEqual([], stats['sessions'])
