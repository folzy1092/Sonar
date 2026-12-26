"""Локальное подключение к одноразовому профилю проверочной сборки."""
from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest


smoke = runpy.run_path(str(Path(__file__).with_name("installed-smoke.py")))
BROWSER = "/devtools/browser/f17689bd-096c-42c7-bf10-a1f5e9b4a210"


class InstalledSmokeTests(unittest.TestCase):
    def test_endpoint_from_the_temporary_profile_only(self):
        for nested in (False, True):
            with self.subTest(nested=nested), TemporaryDirectory() as temp:
                profile = Path(temp)
                folder = profile / "EBWebView" if nested else profile
                folder.mkdir(exist_ok=True)
                marker = folder / "DevToolsActivePort"
                marker.write_text("43210\n" + BROWSER, encoding="ascii")
                self.assertEqual(smoke["profile_endpoint"](profile), f"ws://127.0.0.1:43210{BROWSER}")

    def test_missing_incomplete_or_wrong_endpoint_is_not_used(self):
        with TemporaryDirectory() as temp:
            profile = Path(temp)
            self.assertIsNone(smoke["profile_endpoint"](profile))
            for content in ("", "43123", "0\n" + BROWSER, "70000\n" + BROWSER, "43123\n/devtools/page/1",
                            "43123\nws://example.invalid/path", "43123\n" + BROWSER + "?x"):
                with self.subTest(content=content):
                    (profile / "DevToolsActivePort").write_text(content, encoding="ascii")
                    self.assertIsNone(smoke["profile_endpoint"](profile))

    def test_process_stopped_before_startup(self):
        with TemporaryDirectory() as temp:
            with self.assertRaisesRegex(RuntimeError, "exit=12"):
                smoke["attach"](None, Path(temp), SimpleNamespace(poll=lambda: 12))


if __name__ == "__main__":
    unittest.main()
