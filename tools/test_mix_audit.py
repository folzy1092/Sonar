import io
import unittest

from mix_audit import BLEND, MIX, android_summary, mix_summary


def stream(cols, *rows):
    return io.StringIO(",".join(cols) + "\n" + "\n".join(rows))


class SummaryTests(unittest.TestCase):
    def test_days_modes_and_outcomes(self):
        a, b = mix_summary(stream(MIX,
            "2026-12-23,windows,1.2.0,mode,own,,,,,,10,0,0",
            "2026-12-24,windows,1.2.0,mode,own,,,,,,0,1,1",
            "2026-12-24,windows,1.2.0,track,own,finish,120,,text,sc,,,",
            "2026-12-24,windows,1.2.0,track,own,skip,,,,sc,,,",
            "2026-12-24,windows,1.2.0,track,own,partial,,,,sc,,,"))
        self.assertEqual((a["served_minus_tracks"], b["served_minus_tracks"]), (10, -3))
        self.assertEqual((b["tracks"], b["with_bpm"], b["skipped_minus_skip"], b["finished_minus_finish"]), (3, 1, 0, 0))
        self.assertNotIn("text", str(b))

    def test_missing_mode_counter_is_unknown(self):
        row, = mix_summary(stream(MIX, "2026-12-23,windows,1,track,own,finish,120,,,sc,,,"))
        self.assertIsNone(row["served_minus_tracks"])

    def test_split_android_by_version_effect_and_planned_duration(self):
        groups = list(android_summary(stream(BLEND + ["b_clock_stall"],
            "2026-12-23,android,1,filter,0,0,,,,,0,,1,",
            "2026-12-23,android,1,filter,8,0,,,,,0,,1,",
            "2026-12-23,android,1,filter,4,0,,,,,0,-1,0,",
            "2026-12-23,android,1,smooth,8,0,,,,,0,,0,",
            "2026-12-23,android,2,filter,8,0,,,,,0,,1,",
            "2026-12-23,ios,1,filter,8,0,,,,,0,,0,1")))
        self.assertEqual(len(groups), 4)
        self.assertEqual(groups[1], dict(version="1", kind="filter", positive_plan_length=True, rows=2, fallback=1, rated=1))
        self.assertEqual(sum(r["fallback"] for r in groups if r["positive_plan_length"]), 2)

    def test_reject_truncated_or_invalid_export(self):
        with self.assertRaises(ValueError):
            list(mix_summary(stream(MIX, "обрезано на 200000")))
        with self.assertRaises(ValueError):
            list(android_summary(stream(BLEND, "2026-12-23,android,1,filter,nan,0,,,,,0,,1")))
