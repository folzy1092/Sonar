"""Проверка структуры профиля без устройства, декодера и сети."""
import json
import math
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from xml.etree import ElementTree

import studio_fixture as studio
from studio_audio import measure


class StudioFixtureTest(unittest.TestCase):
    def test_isolated_avd_only(self):
        with patch.object(studio.sp, "run") as adb:
            for serial in ["physical-device", "emulator-3;test", ""]:
                with self.assertRaises(SystemExit):
                    studio.install(serial)
            adb.assert_not_called()
            adb.return_value.stdout = b"AnotherPhone"
            with self.assertRaises(SystemExit):
                studio.install("emulator-5554")
            self.assertEqual(1, adb.call_count)

    def test_oreo_name_only_when_modern_property_missing(self):
        shell = Mock(side_effect=['', 'SonarStudioMin'])
        self.assertTrue(studio.studio_emulator('emulator-5592', shell))
        self.assertEqual([('getprop', 'ro.boot.qemu.avd_name'), ('getprop', 'ro.kernel.qemu.avd_name')],
                         [c.args for c in shell.call_args_list])
        for values in (['', ''], ['', 'Other'], ['Other', 'SonarStudioMin']):
            self.assertFalse(studio.studio_emulator('emulator-5592', Mock(side_effect=values)))

    def test_network_and_existing_profile(self):
        for values in [[b'0'], [b'1', b'1'], [b'1', b'0', b'files', b''], [b'1', b'0', b'cache', b'111']]:
            replies = [Mock(stdout=v) for v in [b'SonarStudioPhone'] + values]
            with patch.object(studio.sp, 'run', side_effect=replies), patch.object(studio, 'make_fixture') as make:
                with self.assertRaises(SystemExit):
                    studio.install("emulator-5554")
                make.assert_not_called()

    def test_output_channel_order(self):
        rate = 4000
        def make(freq):
            return [0.1*math.sin(math.tau*freq*t/rate) for t in range(rate)]
        left, right = make(294), make(612)
        silence = [0.0] * rate
        valid = measure(left, right, rate, 1)
        self.assertTrue(valid["stereo_detected"])
        self.assertEqual(294, valid["L"]["frequency"])
        self.assertEqual(612, valid["R"]["frequency"])
        for a, b in [(right, left), (left, left), (left, silence), (silence, silence)]:
            self.assertFalse(measure(a, b, rate, 1)["stereo_detected"])
        self.assertEqual(1000, measure(silence, silence, rate, 1)["silent_windows_ms"])

    def test_blend90_uses_long_distinct_tracks_without_changing_library(self):
        def write_stub(argv, **kw):
            Path(argv[-1]).write_bytes(b"x")

        with TemporaryDirectory() as tmp, patch.object(studio.sp, "run", side_effect=write_stub):
            root = Path(tmp)
            studio.make_fixture(root, blend90=True)
            downloads = json.loads((root / "files/Downloads/downloads.json").read_text())
            tracks = [item["track"] for item in downloads]
            self.assertEqual(48, len(tracks))
            playlist = json.loads((root / "files/collections.json").read_text())["playlists"][0]
            self.assertEqual("Studio 90", playlist["name"])
            picked = playlist["tracks"]
            self.assertEqual(["sc:studio17", "sc:studio9", "sc:studio41"], [t["ref"] for t in picked])
            self.assertEqual([90_000] * 3, [t["duration_ms"] for t in picked])
            self.assertEqual(3, len({t["cover_url"] for t in picked}))
            self.assertEqual([tracks[16], tracks[8], tracks[40]], picked)
            likes = ElementTree.parse(root / "shared_prefs/likes.xml").findtext("string")
            self.assertEqual(picked + [t for t in tracks if t not in picked],
                             [item["track"] for item in json.loads(likes)])
            settings = ElementTree.parse(root / "shared_prefs/settings.xml")
            self.assertEqual("true", settings.find("boolean[@name='audio.blend']").get("value"))

    def test_long_library_keeps_short_queue_and_unique_refs(self):
        with TemporaryDirectory() as tmp, patch.object(studio.sp, "run",
                side_effect=lambda argv, **kw: Path(argv[-1]).write_bytes(b"signal")):
            root = Path(tmp)
            studio.make_long_fixture(root)
            folder = root / "files/Downloads"
            entries = json.loads((folder / "downloads.json").read_text())
            small, long = json.loads((root / "files/collections.json").read_text())["playlists"]
            self.assertEqual([90_000] * 3, [t["duration_ms"] for t in small["tracks"]])
            self.assertEqual([e["track"] for e in entries], long["tracks"])
            self.assertEqual(2000, len({t["ref"] for t in long["tracks"]}))
            self.assertEqual(2000, len({e["file"] for e in entries}))
            self.assertEqual(48, len({(folder / e["file"]).stat().st_ino for e in entries}))

    def test_profile_links(self):
        def write_stub(argv, **kw):
            self.assertTrue(kw["check"])
            self.assertIn(argv[0], ["magick", "ffmpeg"])
            Path(argv[-1]).write_bytes(b"x")

        with TemporaryDirectory() as tmp, patch.object(studio.sp, "run", side_effect=write_stub):
            root = Path(tmp)
            studio.make_fixture(root)
            folder = root / "files/Downloads"
            downloads = json.loads((folder / "downloads.json").read_text())
            tracks = [item["track"] for item in downloads]
            self.assertEqual(48, len(set(t["ref"] for t in tracks)))
            self.assertEqual(6, len(set(t["album"]["ref"] for t in tracks)))
            for row in downloads:
                track = row["track"]
                self.assertEqual(row["bytes"], (folder / row["file"]).stat().st_size)
                self.assertTrue((folder / "covers" / row["cover"]).is_file())
                self.assertTrue(track["cover_url"].startswith("https://covers.invalid/"))
                lyrics = folder / "lyrics" / (track["ref"].replace(":", "%3A") + ".json")
                data = json.loads(lyrics.read_text())
                self.assertEqual(track["ref"], data["ref"])
                self.assertEqual(track["duration_ms"], 1000 * data["lyrics"]["lines"][-1]["end"])
            playlist = json.loads((root / "files/collections.json").read_text())["playlists"][0]
            self.assertEqual(playlist["tracks"], tracks)
            likes = ElementTree.parse(root / "shared_prefs/likes.xml").findtext("string")
            self.assertEqual([item["track"] for item in json.loads(likes)], tracks)
            settings = ElementTree.parse(root / "shared_prefs/settings.xml")
            self.assertEqual("true", settings.find("boolean[@name='general.offline']").get("value"))


if __name__ == "__main__":
    unittest.main()
