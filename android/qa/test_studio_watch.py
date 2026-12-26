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
            state=PlaybackState {state=PAUSED(2), position=1225, buffered position=2305}
            metadata: description=Name
            package=com.folzy.sonar.other
            state=PlaybackState {state=NONE(0), position=0}
        """
        stats = studio_watch.sample(gfx, mem, sessions)
        self.assertEqual([dict(state="PAUSED", active=True, position_ms=1225)], stats["sessions"])
        self.assertEqual(23, stats["frame_p95_ms"])
        self.assertEqual(3, stats["janky_frames"])
        self.assertEqual(23000, stats["pss_kb"])
        self.assertNotIn('Name', str(stats))

    def test_missing_measurement_is_not_zero(self):
        stats = studio_watch.sample("", "", "  package=")
        self.assertIsNone(stats['pss_kb'])
        self.assertIsNone(stats['janky_frames'])
        self.assertEqual([], stats['sessions'])
