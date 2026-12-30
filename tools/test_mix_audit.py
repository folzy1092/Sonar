import io
import unittest

from mix_audit import BLEND, MIX, MIX_V2, android_summary, blend_summary, mix_summary, report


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

    def test_invalid_track_measurement_or_source_is_not_counted(self):
        for bpm, source in (("nan", "sc"), ("0", "sc"), ("401", "sc"), ("inf", "sc"),
                            ("-3", "sc"), ("", "private"), ("", "")):
            with self.subTest(bpm=bpm, source=source), self.assertRaises(ValueError):
                list(mix_summary(stream(MIX, f"2026-12-24,ios,1,track,own,skip,{bpm},,,{source},,,")))

    def test_mix_preserves_repeated_rows_and_splits_outcomes_by_source_and_bpm(self):
        track = "2026-12-24,ios,1,track,own,skip,120,,hidden,sc,,,"
        row, = mix_summary(stream(MIX, track, track,
            "2026-12-24,ios,1,track,own,finish,,,,sc,,,",
            "2026-12-24,ios,1,track,own,partial,400,,,ym,,,",
            "2026-12-24,ios,1,mode,own,,,,,,4,2,1"))
        self.assertEqual((row["tracks"], row["with_bpm"], row["repeat_track_rows"]), (4, 3, 1))
        self.assertEqual(row["by_source_bpm"], [
            dict(source="sc", has_bpm=False, tracks=1, skip=0, partial=0, finish=1),
            dict(source="sc", has_bpm=True, tracks=2, skip=2, partial=0, finish=0),
            dict(source="ym", has_bpm=True, tracks=1, skip=0, partial=1, finish=0)])
        self.assertNotIn("hidden", str(row))
        self.assertNotIn("manual", str(row))

    def test_report_counts_every_platform_and_keeps_empty_ratings_separate(self):
        duplicate = "2026-12-24,ios,1,filter,8,0,,,,,0,-1,0,1"
        stats = report(stream(MIX), stream(BLEND + ["b_clock_stall"],
            duplicate, duplicate,
            "2026-12-24,ios,1,filter,8,0,,,,,0,,0,",
            "2026-12-24,ios,1,filter,8,0,,,,,0,1,0,0",
            "2026-12-24,android,1,none,0,0,,,,,0,,1,",
            "2026-12-24,windows,1,filter,8,0,,,,,0,,1,"))
        self.assertEqual(len(stats["android"]), 1)
        self.assertEqual(stats["android"][0]["rows"], 1)
        self.assertEqual(stats["blend_totals"], dict(rows=6, rated=3, unrated=3, negative=2,
                         fallback=2, zero_plan_length=1, repeat_rows=1))
        android, ios, windows = stats["blend"]
        self.assertFalse(android["positive_plan_length"])
        self.assertEqual((ios["rated"], ios["unrated"], ios["negative"]), (3, 1, 2))
        self.assertEqual((ios["clock_observed"], ios["clock_stall"]), (3, 2))
        self.assertEqual((windows["platform"], windows["clock_observed"]), ("windows", 0))

    def test_invalid_blend_on_other_platform_is_not_silently_ignored(self):
        for row in ("2026-12-24,windows,1,filter,nan,0,,,,,0,,1,",
                    "2026-12-24,windows,1,filter,8,0,,,,,0,,0,1",
                    "2026-12-24,ios,1,filter,8,0,,,,,0,,1,0",
                    "2026-12-24,ios,1,filter,8,0,,,,,0,0,0,"):
            with self.subTest(row=row), self.assertRaises(ValueError):
                list(android_summary(stream(BLEND + ["b_clock_stall"], row)))

    def test_totals_distinguish_tracks_and_mode_rows_across_groups(self):
        mode = "2026-12-24,windows,1,mode,own,,,,,,3,1,2"
        track = "2026-12-24,windows,1,track,own,skip,100,,genre,sc,,,"
        stats = report(stream(MIX, mode, mode, track, track, track.replace("genre", "other"),
            "2026-12-23,ios,2,track,calm,finish,,,,ym,,,",
            "2026-12-23,ios,2,track,calm,partial,,,,ym,,,"), stream(BLEND))
        self.assertEqual(stats["mix_totals"], dict(rows=7, tracks=5, mode_rows=2, with_bpm=3,
                         skip=3, finish=1, partial=1, repeat_track_rows=1, repeat_mode_rows=1))
        self.assertEqual(stats["blend_totals"]["rows"], 0)
        self.assertEqual(stats["mix"][1]["served"], 6)

    def test_macos_v1_mix_and_blend_preserve_legacy_rules(self):
        track = "2026-12-24,macos,1,track,seed,finish,120,,,sc,,,"
        blend = "2026-12-24,macos,1,filter,8,0,,,,,0,,0"
        result = report(stream(MIX, track, track), stream(BLEND, blend))
        row, = result["mix"]
        self.assertEqual((row["platform"], row["mode"], row["tracks"], row["repeat_track_rows"]),
                         ("macos", "seed", 2, 1))
        row, = result["blend"]
        self.assertEqual((row["platform"], row["rows"], row["unrated"]), ("macos", 1, 1))
        self.assertEqual(result["android"], [])
        row, = blend_summary(stream(BLEND + ["b_clock_stall"], blend + ","))
        self.assertEqual(row["clock_observed"], 0)
        with self.assertRaises(ValueError):
            list(blend_summary(stream(BLEND + ["b_clock_stall"], blend + ",1")))

    def test_v2_seed_and_fresh_stay_separate_on_macos(self):
        track = "2026-12-24,macos,1.2.0,track,seed,finish,120,,,sc,,,,2,10,1,"
        seed = track + "a" * 32 + "," + "b" * 32 + ",natural_end"
        fresh = track.replace(",seed,", ",fresh,") + "a" * 32 + "," + "c" * 32 + ",natural_end"
        mode = "2026-12-24,macos,1.2.0,mode,seed,,,,,,2,0,1,2,10,1,," + "d" * 32 + ","
        rows = list(mix_summary(stream(MIX_V2, mode, seed, seed, fresh)))
        self.assertEqual([(r["mode"], r["tracks"], r["repeat_track_rows"]) for r in rows],
                         [("fresh", 1, 0), ("seed", 1, 1)])
        self.assertEqual(rows[1]["served"], 2)

    def test_v2_unknown_mode_platform_and_missing_consent_still_rejected(self):
        row = ("2026-12-24,windows,1.2.0,track,seed,finish,120,,,sc,,,,2,10,1,"
               + "a" * 32 + "," + "b" * 32 + ",natural_end")
        for bad in (row.replace(",seed,", ",other,"),
                    row.replace(",windows,", ",linux,"),
                    row.replace(",2,10,1,", ",2,10,0,")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                list(mix_summary(stream(MIX_V2, bad)))
