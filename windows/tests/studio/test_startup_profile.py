"""T08. Локально проверяется подготовка прогона, само окно измеряется только в Windows CI."""
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
import json
from tempfile import TemporaryDirectory
from unittest import TestCase, main
from unittest.mock import Mock, patch
from types import SimpleNamespace

spec = spec_from_file_location("installed_smoke", Path(__file__).parents[2] / "scripts" / "installed-smoke.py")
smoke = module_from_spec(spec)
spec.loader.exec_module(smoke)


class PreviewWindow(TestCase):
    steps = ["offline", "library", "playlists", "offline-confirmed", "player", "empty-player"]

    def setUp(self):
        self.app = Mock(pid=1729)
        self.app.poll.return_value = None
        self.exe = Path("Sonar/sonar.exe")
        self.report = {"checks": {}, "issues": []}
        report = patch.object(smoke, "report", self.report)
        report.start()
        self.addCleanup(report.stop)

    def test_requires_empty_hosted_preview_without_dev_permissions(self):
        with TemporaryDirectory() as tmp, patch.object(smoke, "os") as system:
            system.name = "nt"
            system.environ = {"APPDATA": tmp, "GITHUB_ACTIONS": "true", "GITHUB_JOB": "preview",
                              "GITHUB_REF": "refs/heads/qa", "RUNNER_ENVIRONMENT": "github-hosted",
                              "RUNNER_OS": "Windows"}
            system.getenv = system.environ.get
            smoke.require_preview_guest()
            with self.assertRaises(RuntimeError):
                smoke.fresh_guest_database()
            with self.assertRaises(RuntimeError):
                with smoke.driven_webview(None, None, None):
                    self.fail()
            for key in ["GITHUB_ACTIONS", "GITHUB_JOB", "RUNNER_ENVIRONMENT", "RUNNER_OS", "GITHUB_REF"]:
                with self.subTest(key=key), patch.dict(system.environ, {key: "refs/heads/dev"}):
                    with self.assertRaises(RuntimeError):
                        smoke.require_preview_guest()
            profile = Path(tmp) / "com.folzy.sonar"
            profile.mkdir()
            for file in ["sonar.db", "sonar.db-wal"]:
                (profile / file).touch()
                with self.assertRaises(RuntimeError):
                    smoke.require_preview_guest()
                (profile / file).unlink()

    def test_native_result_does_not_hide_missing_webview(self):
        with patch.object(smoke, "attach", side_effect=RuntimeError("DevToolsActivePort missing")), \
                patch.object(smoke.subprocess, "check_output", return_value="\n".join(self.steps)) as native:
            with self.assertRaisesRegex(RuntimeError, "DevToolsActivePort missing"):
                smoke.preview_window(None, None, self.app, self.exe, None)
        self.assertEqual(self.report["checks"], {"preview-uia": self.steps})
        self.assertEqual(native.call_args.args[0][-2:], ["-PreviewPid", str(self.app.pid)])
        self.assertEqual(native.call_args.kwargs["env"]["SONAR_CHECK_EXE"], str(self.exe))
        self.app.terminate.assert_not_called()

    def test_incomplete_navigation_still_runs_webview_checks(self):
        with patch.object(smoke, "attach") as attach, patch.object(smoke, "connect") as connect, \
                patch.object(smoke, "inspect_window") as inspect, patch.object(smoke, "issue") as issue, \
                patch.object(smoke.subprocess, "check_output", return_value="\n".join(self.steps[:-1])):
            smoke.preview_window(None, None, self.app, self.exe, Path("."))
            issue.assert_called_once()
            self.assertNotIn("preview-uia", self.report["checks"])
            connect.assert_called_once_with(attach.return_value)
            inspect.assert_called_once_with(connect.return_value, Path("."))

    def test_native_timeout_preserves_original_connection_error(self):
        with patch.object(smoke, "attach", side_effect=RuntimeError("DevToolsActivePort missing")), \
                patch.object(smoke.subprocess, "check_output", side_effect=smoke.subprocess.TimeoutExpired("UIA", 95)), \
                patch.object(smoke, "issue") as issue:
            with self.assertRaisesRegex(RuntimeError, "DevToolsActivePort missing"):
                smoke.preview_window(None, None, self.app, self.exe, None)
            issue.assert_called_once()
            self.assertFalse(self.report["checks"])

    def test_no_automation_on_exited_process(self):
        self.app.poll.return_value = 2
        with patch.object(smoke, "attach", side_effect=RuntimeError("exit=2")), \
                patch.object(smoke.subprocess, "check_output") as native, patch.object(smoke, "issue") as issue:
            with self.assertRaisesRegex(RuntimeError, "exit=2"):
                smoke.preview_window(None, None, self.app, self.exe, None)
            native.assert_not_called()
            issue.assert_called_once()

    def test_policy_is_not_an_offline_result(self):
        offline = "Нет доступа к сети: включён офлайн-режим"
        disabled = "clip_search_disabled"
        for released, clips in [("false", disabled), ("true", offline)]:
            replies = [None, True, smoke.Error(offline), smoke.Error(clips), smoke.Error(clips)]
            with patch.object(smoke, "invoke", side_effect=replies) as invoke, \
                    patch.object(Path, "read_text", return_value=released):
                smoke.offline_checks(None)
            self.assertEqual([c.args[1] for c in invoke.call_args_list],
                             ["set_setting", "offline_state", "lyrics_translate", "clip_search", "clip_search"])
            self.assertEqual(self.report["checks"], {"offline": offline, "current": clips, "manual": clips})
        with patch.object(smoke, "invoke", side_effect=[None, False]) as invoke:
            with self.assertRaises(RuntimeError):
                smoke.offline_checks(None)
            self.assertEqual(invoke.call_count, 2)

    def test_incorrect_reasons_and_accepted_requests_fail_individually(self):
        replies = [None, True, smoke.Error("clip_search_disabled"), smoke.Error("офлайн"), {"items": []}]
        with patch.object(smoke, "invoke", side_effect=replies), patch.object(Path, "read_text", return_value="false"), \
                patch.object(smoke, "issue") as issue:
            smoke.offline_checks(Mock())
            self.assertEqual(issue.call_count, 3)
            self.assertFalse(self.report["checks"])


class StartupProfile(TestCase):
    def test_webview_requires_runner_port_and_local_browser(self):
        path = '/devtools/browser/ca4cdd87-ae6a-417f-8fa5-f29ac9b37e15'
        expected = 'ws://127.0.0.1:45678' + path
        for name in ('localhost', '127.0.0.1', '[::1]'):
            self.assertEqual(smoke.webview_ws(45678, f'ws://{name}:45678{path}'), expected)
        for url in ('ws://other:45678' + path, 'ws://127.0.0.1:45677' + path, expected + '?x',
                    expected.replace('/browser/', '/page/'), '', 'http://127.0.0.1:45678' + path):
            with self.assertRaises(RuntimeError):
                smoke.webview_ws(45678, url)

    def test_only_webview_in_test_process_tree_owns_port(self):
        ps = SimpleNamespace(CONN_LISTEN="LISTEN", NoSuchProcess=ProcessLookupError)
        parent, web, other, gone = Mock(), Mock(), Mock(), Mock()
        gone.name.side_effect = ProcessLookupError
        web.name.return_value = "msedgewebview2.exe"
        other.name.return_value = "other.exe"
        parent.children.return_value = [other, gone, web]
        flags = {}
        listener = SimpleNamespace(status="LISTEN", laddr=("127.0.0.1", 45678))
        web.net_connections.return_value = [listener]
        self.assertTrue(smoke.own_listener(parent, 45678, ps, flags))
        parent.children.assert_called_once_with(recursive=True)
        other.net_connections.assert_not_called()
        self.assertTrue(flags["runtime"])
        self.assertFalse(smoke.own_listener(parent, 45677, ps, flags))
        for host, status in [("0.0.0.0", "LISTEN"), ("127.0.0.1", "ESTABLISHED")]:
            web.net_connections.return_value = [SimpleNamespace(status=status, laddr=(host, 45678))]
            self.assertFalse(smoke.own_listener(parent, 45678, ps, flags))
        web.net_connections.return_value = [listener, listener]
        self.assertFalse(smoke.own_listener(parent, 45678, ps, flags))

    def test_local_address_matches_one_owner_even_with_dual_stack(self):
        ps = SimpleNamespace(CONN_LISTEN="LISTEN", NoSuchProcess=ProcessLookupError)
        parent, web, second = Mock(), Mock(pid=101), Mock(pid=102)
        web.name.return_value = second.name.return_value = "msedgewebview2.exe"
        parent.children.return_value = [web]
        ipv6 = SimpleNamespace(status="LISTEN", laddr=("::1", 45678))
        ipv4 = SimpleNamespace(status="LISTEN", laddr=("127.0.0.1", 45678))
        web.net_connections.return_value = [ipv6]
        self.assertEqual(smoke.own_listener(parent, 45678, ps, {}), "::1")
        suffix = ":45678/devtools/browser/ca4cdd87-ae6a-417f-8fa5-f29ac9b37e15"
        self.assertEqual(smoke.webview_ws(45678, "ws://localhost" + suffix, "::1"), "ws://[::1]" + suffix)
        web.net_connections.return_value = [ipv6, ipv4]
        self.assertEqual(smoke.own_listener(parent, 45678, ps, {}), "127.0.0.1")
        parent.children.return_value = [web, second]
        second.net_connections.return_value = [ipv4]
        self.assertIsNone(smoke.own_listener(parent, 45678, ps, {}))
        with self.assertRaises(RuntimeError):
            smoke.webview_endpoint(45678, "other")

    def test_reject_wrong_job_before_creating_profile(self):
        with TemporaryDirectory() as tmp, patch.dict(smoke.os.environ, {}, clear=True):
            profile = Path(tmp) / 'profile'
            with self.assertRaises(RuntimeError):
                with smoke.driven_webview(None, None, profile):
                    self.fail('unexpected launch')
            self.assertFalse(profile.exists())

    def test_v2_export_must_have_all_fields_once(self):
        keys = smoke.profile_fields()
        self.assertTrue({'appearance.mode', 'lyrics.size', 'audio.eq', 'hotkeys.quick'} <= keys)
        rows = [[key, None] for key in sorted(keys)]
        with TemporaryDirectory() as tmp:
            target = Path(tmp) / 'fixture.sonarprefs'
            def write(pairs):
                target.write_text(json.dumps(['sonarprefs', 2, 'windows', pairs]), encoding='utf-8')
            write(rows)
            self.assertEqual(smoke.verified_profile_file(target)[1].keys(), keys)
            for variant in (rows[1:], rows + [rows[0]], rows + [['unexpected', 0]]):
                write(variant)
                with self.assertRaises(AssertionError):
                    smoke.verified_profile_file(target)
            target.write_bytes(b' ' * 65537)
            with self.assertRaises(AssertionError):
                smoke.verified_profile_file(target)

    def test_only_fresh_hosted_dev(self):
        with TemporaryDirectory() as tmp, patch.object(smoke, "os") as system:
            system.name = "nt"
            system.environ = {"APPDATA": tmp, "GITHUB_ACTIONS": "true", "GITHUB_REF": "refs/heads/dev",
                              "RUNNER_ENVIRONMENT": "github-hosted", "RUNNER_OS": "Windows"}
            system.getenv = system.environ.get
            db = smoke.fresh_guest_database()
            for key in ["GITHUB_ACTIONS", "GITHUB_REF", "RUNNER_ENVIRONMENT", "RUNNER_OS"]:
                with self.subTest(key=key), patch.dict(system.environ, {key: ""}):
                    with self.assertRaises(RuntimeError):
                        smoke.fresh_guest_database()
            db.parent.mkdir()
            db.touch()
            with self.assertRaises(RuntimeError):
                smoke.fresh_guest_database()

    def test_no_writes_outside_empty_guest(self):
        allowed = {"offline_state": True, "account_status": {"signed_in": False, "user": None},
                   "settings_profile_v2_effective": {"available": True, "scopeToken": "guest"},
                   "playlists": [], "liked_refs": []}
        for key, value in [("offline_state", False), ("account_status", {"signed_in": True}),
                           ("settings_profile_v2_effective", {"available": False}),
                           ("playlists", [{}]), ("liked_refs", ["sc:1"])]:
            replies = {**allowed, key: value}
            with self.subTest(key=key), patch.object(smoke, "invoke", lambda page, cmd: replies[cmd]):
                with self.assertRaises(RuntimeError):
                    smoke.seed_startup(None, Path(__file__))

    def test_distinct_ten_thousand(self):
        batches = dict(smoke.synthetic_lists())
        self.assertEqual(len(batches), 100)
        self.assertTrue(all(len(rows) == 100 for rows in batches.values()))
        self.assertEqual(len({row["ref"] for rows in batches.values() for row in rows}), 10000)

    def test_native_time_is_separate_and_checks_all_three_observations(self):
        valid = dict(launch_to_button_ms=311, launch_to_library_tab_ms=445, tray_to_library_tab_ms=152)
        result = smoke.native_times(json.dumps(valid))
        self.assertEqual(result["tracks"], 10000)
        self.assertEqual(result["source"], "UI Automation")
        for invalid in [dict(valid, launch_to_button_ms=450), dict(valid, tray_to_library_tab_ms=0),
                        dict(valid, launch_to_library_tab_ms=True), {}, [], dict(valid, more=5)]:
            with self.assertRaises(RuntimeError):
                smoke.native_times(json.dumps(invalid))

    def test_tray_tracks_the_exact_window_and_compares_handles_as_pointers(self):
        scripts = Path(smoke.__file__).parent
        native = (scripts / "startup-uia.ps1").read_text(encoding="utf-8")
        for source in (native, Path(smoke.__file__).read_text(encoding="utf-8")):
            self.assertNotRegex(source, r"MainWindowHandle\s+-(ne|eq)\s+0\b")
            self.assertIn("[IntPtr]::Zero", source)
        self.assertIn("GetWindowThreadProcessId", native)
        self.assertIn("IsWindowVisible", native)
        self.assertIn("Test-SonarWindowVisible $app $initialWindow", native)
        self.assertIn("$app.MainWindowHandle -ne $initialWindow", native)

    def test_native_fixture_never_overwrites_and_is_retired_on_error(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            db = root / "app" / "sonar.db"
            original = root / "t08-guest.db"
            original.write_bytes(b"test")
            with self.assertRaisesRegex(ValueError, "measurement"):
                with smoke.isolated_fixture(root, db):
                    self.assertTrue(db.samefile(original))
                    db.with_name("sonar.db-wal").touch()
                    raise ValueError("measurement")
            self.assertFalse(any(db.parent.glob("sonar.db*")))
            for suffix in ("", "-wal", "-shm", "-journal"):
                path = db.with_name("sonar.db" + suffix)
                path.write_bytes(b"existing")
                with self.assertRaises(RuntimeError):
                    with smoke.isolated_fixture(root, db):
                        self.fail()
                self.assertEqual(path.read_bytes(), b"existing")
                path.unlink()

    def test_clock_order(self):
        marks = {"origin": 1200, "interactive": 500, "ready": 650}
        self.assertEqual(smoke.startup_times({"started": 1000}, marks),
                         {"process_to_interactive_ms": 700, "process_to_library_ms": 850})
        with self.assertRaises(RuntimeError):
            smoke.startup_times({"started": 1000}, dict(marks, ready=10))


if __name__ == "__main__":
    main()
