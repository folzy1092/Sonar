"""T08. Локально проверяется подготовка прогона, само окно измеряется только в Windows CI."""
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main
from unittest.mock import patch

spec = spec_from_file_location("installed_smoke", Path(__file__).parents[2] / "scripts" / "installed-smoke.py")
smoke = module_from_spec(spec)
spec.loader.exec_module(smoke)


class StartupProfile(TestCase):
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

    def test_clock_order(self):
        marks = {"origin": 1200, "interactive": 500, "ready": 650}
        self.assertEqual(smoke.startup_times({"started": 1000}, marks),
                         {"process_to_interactive_ms": 700, "process_to_library_ms": 850})
        with self.assertRaises(RuntimeError):
            smoke.startup_times({"started": 1000}, dict(marks, ready=10))


if __name__ == "__main__":
    main()
