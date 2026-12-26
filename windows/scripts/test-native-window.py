"""Проверка отчёта установленного клиента без доступа к окнам пользователя."""
from pathlib import Path
from types import SimpleNamespace
import runpy
import subprocess
import unittest
from unittest.mock import patch


smoke = runpy.run_path(str(Path(__file__).with_name('installed-smoke.py')))


class NativeWindowTest(unittest.TestCase):
    def setUp(self):
        smoke["report"].pop("native_window", None)
        self.app = SimpleNamespace(pid=834, poll=lambda: None)

    @patch("subprocess.check_output")
    def test_capture_only_the_launched_process(self, call):
        call.return_value = '{"width":1060,"height":780,"buttons":8,"documents":1,"captured":true}'
        smoke["native_window"](self.app)
        self.assertEqual(smoke["report"]["native_window"]["buttons"], 8)
        self.assertIn("834", call.call_args.args[0])
        self.assertGreater(call.call_args.kwargs["timeout"], 0)

    @patch("subprocess.check_output")
    def test_no_window_lookup_after_exit(self, call):
        self.app.poll = lambda: 1
        smoke["native_window"](self.app)
        call.assert_not_called()

    @patch("subprocess.check_output")
    def test_original_error_survives_an_unavailable_window(self, call):
        for error in (OSError(), subprocess.TimeoutExpired("powershell", 20), ValueError()):
            call.side_effect = error
            with self.assertRaisesRegex(RuntimeError, "original"):
                try:
                    raise RuntimeError("original")
                except RuntimeError:
                    smoke["native_window"](self.app)
                    raise
            self.assertEqual(smoke["report"]["native_window"]["error"], type(error).__name__)


if __name__ == "__main__":
    unittest.main()
