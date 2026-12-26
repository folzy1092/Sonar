"""Синтетические строки локальной проверки. Идентификаторы не покидают процесс."""
import csv
import io
import json
import unittest
from pathlib import Path
import subprocess
import sys
import tempfile

import mix_audit as audit


def table(header, *items):
    stream = io.StringIO()
    writer = csv.DictWriter(stream, fieldnames=header)
    writer.writeheader()
    writer.writerows(items)
    stream.seek(0)
    return stream


def event(n, outcome="skip", reason="manual_next", **overrides):
    row = dict(day="2026-12-21", platform="android", app_version="1.2.0", row="track", mode="own",
               source="local", genre="Hip-Hop", bpm="130", outcome=outcome, reason=reason, build="123",
               schema="2", consent="1", session_id="a"*32, event_id=f"{n:032x}")
    row.update(overrides)
    return row


def stats(*items):
    return audit.report(table(audit.MIX_V2, *items), table(audit.BLEND))


class LocalMixTests(unittest.TestCase):
    def test_legacy_genre_is_a_bucket_and_never_free_text(self):
        rows = []
        for i, genre in enumerate(["Hip-Hop", " Рэп ", "", "=private,SENTINEL", "pop SENTINEL", "POP"]):
            item = event(i, genre=genre)
            rows.append({k: v for k, v in item.items() if k in audit.MIX})
        data = audit.report(table(audit.MIX, *rows), table(audit.BLEND))
        group, = data["mix"]
        self.assertEqual({g["genre"]: g["tracks"] for g in group["by_genre"]},
                         {"hip_hop": 2, "unknown": 1, "other": 2, "pop": 1})
        self.assertEqual(data["mix_totals"]["tracks"], 6)
        self.assertNotIn("by_reason", group)
        self.assertNotIn("SENTINEL", json.dumps(data))

    def test_reason_and_distinct_events_do_not_convert_preview_or_error_to_skips(self):
        mode = event(1, "", "", row="mode", session_id="", bpm="", genre="", source="",
                     served="4", skipped="2", finished="1")
        track = event(2, genre="SENTINEL")
        data = stats(mode, mode, track, track, event(3, genre="SENTINEL"),
                     event(4, "partial", "list_change"), event(5, "finish", "natural_end"),
                     event(6, "preview", "preview"), event(7, "error", "decode_error", bpm=""))
        group, = data["mix"]
        totals = data["mix_totals"]
        self.assertEqual((totals["input_rows"], totals["rows"], totals["tracks"], totals["with_bpm"]),
                         (9, 7, 4, 4))
        self.assertEqual((totals["mode_rows"], totals["repeat_mode_rows"], totals["repeat_track_rows"]), (1, 1, 1))
        self.assertEqual((group["skip"], group["partial"], group["finish"], group["preview"], group["error"]),
                         (2, 1, 1, 1, 1))
        self.assertEqual((group["served_minus_tracks"], group["skipped_minus_skip"],
                          group["finished_minus_finish"]), (0, 0, 0))
        self.assertEqual(group["by_reason"], dict(manual_next=2, list_change=1, natural_end=1,
                                                  preview=1, decode_error=1))
        for key in ("by_genre", "by_source_bpm"):
            for field in ("tracks", "skip", "partial", "finish", "error", "preview"):
                self.assertEqual(sum(g[field] for g in group[key]), group[field])
        for value in ("SENTINEL", track["event_id"], track["session_id"], "event_id", "session_id"):
            self.assertNotIn(value, json.dumps(data))

    def test_session_across_modes_counted_once_builds_are_separate(self):
        data = stats(event(1), event(2, mode="night"), event(3, build="124"))
        self.assertEqual(data["mix_totals"]["sessions"], 2)
        self.assertEqual(len(data["mix"]), 3)
        self.assertEqual({g["build"] for g in data["mix"]}, {123, 124})
        self.assertTrue(all(g["sessions"] == 1 for g in data["mix"]))

    def test_empty_export_does_not_invent_activity(self):
        data = stats()
        self.assertEqual(data["mix"], [])
        for name in ("sessions", "input_rows", "rows", "error", "preview", "tracks"):
            self.assertEqual(data["mix_totals"][name], 0)

    def test_fail_closed_without_consent_or_with_ambiguous_rows(self):
        invalid = [dict(consent=x) for x in ("0", "", "1 ", "true", "-1")]
        invalid.extend([
            dict(schema="1"), dict(build=""), dict(build="bad"), dict(mode="personal"),
            dict(app_version="personal"), dict(session_id=""), dict(event_id=""),
            dict(event_id="SENTINEL"), dict(session_id="SENTINEL"), dict(reason="SENTINEL"),
            dict(reason="preview"), dict(outcome="preview"), dict(outcome="error"),
            dict(outcome="partial"), dict(row="mode"), dict(served="5"), dict(bpm="SENTINEL"),
            dict(day="SENTINEL"),
        ])
        for overrides in invalid:
            with self.subTest(overrides=overrides), self.assertRaises(ValueError) as err:
                stats(event(1), event(2, **overrides))
            self.assertNotIn("SENTINEL", str(err.exception))
        for change in (dict(build="124"), dict(genre="SENTINEL"), dict(session_id="c"*32)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                stats(event(1), event(1, **change))

    def test_extension_is_not_accepted_in_v1_or_partial_headers(self):
        row = event(1, "preview", "preview")
        for header in (audit.MIX, audit.MIX_V2[:-1], audit.MIX_V2 + ["extra"]):
            with self.subTest(header=header), self.assertRaises(ValueError):
                list(audit.mix_summary(table(header, {k: v for k, v in row.items() if k in header})))


    def test_cli_prints_neither_ids_nor_raw_cells_even_if_consent_missing_late(self):
        with tempfile.TemporaryDirectory() as directory:
            mix = Path(directory, "SENTINEL-mix.csv")
            blend = Path(directory, "SENTINEL-blend.csv")
            blend.write_text(table(audit.BLEND).getvalue(), encoding="utf-8")
            for consent, expected in (("1", 0), ("0", 2)):
                with self.subTest(consent=consent):
                    row = event(1, genre='private "SENTINEL", rock')
                    stream = table(audit.MIX_V2, row, event(2, consent=consent))
                    mix.write_text(stream.getvalue(), encoding="utf-8-sig")
                    result = subprocess.run([sys.executable, "-B", audit.__file__, mix, blend],
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(result.returncode, expected)
                    for text in ("SENTINEL", row["event_id"], row["session_id"]):
                        self.assertNotIn(text, result.stdout + result.stderr)
                    if expected:
                        self.assertEqual(result.stdout, "")
                    else:
                        self.assertEqual(json.loads(result.stdout)["mix_totals"]["input_rows"], 2)
