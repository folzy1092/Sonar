"""Benign configuration regressions for check-dev-release-gates.py. No workflow runs."""
from copy import deepcopy
from pathlib import Path
import runpy
import unittest


HERE = Path(__file__).resolve().parent
POLICY = runpy.run_path(str(HERE / "check-dev-release-gates.py"))
check = POLICY["check"]
GateError = POLICY["GateError"]


class ReleaseGateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflows = POLICY["load"](HERE.parents[1])

    def mutated(self):
        return deepcopy(self.workflows)

    def test_exact_ref_event_path_matrix(self):
        self.assertEqual(check(self.workflows), 225)

    def test_preview_cannot_inherit_a_writable_token(self):
        cfg = self.mutated()
        cfg["ios"]["permissions"]["contents"] = "write"
        with self.assertRaisesRegex(GateError, "workflow defaults"):
            check(cfg)

    def test_preview_cannot_request_oidc_or_write(self):
        for permissions in ({"contents": "write"}, {"contents": "read", "id-token": "write"}):
            with self.subTest(permissions=permissions):
                cfg = self.mutated()
                cfg["windows"]["jobs"]["preview"]["permissions"] = permissions
                with self.assertRaisesRegex(GateError, "no write/OIDC"):
                    check(cfg)

    def test_preview_cannot_use_release_environment_or_signing_secret(self):
        cfg = self.mutated()
        cfg["windows"]["jobs"]["preview"]["environment"] = "default"
        with self.assertRaisesRegex(GateError, "no release environment"):
            check(cfg)

        cfg = self.mutated()
        cfg["windows"]["jobs"]["preview"]["steps"][1]["env"] = {
            "FIXTURE": "${{ secrets.TEST_PLACEHOLDER }}"
        }
        with self.assertRaisesRegex(GateError, "no secret"):
            check(cfg)

    def test_read_only_job_does_not_persist_checkout_credentials(self):
        cfg = self.mutated()
        cfg["server"]["jobs"]["test"]["steps"][0]["with"]["persist-credentials"] = "true"
        with self.assertRaisesRegex(GateError, "credentials must not persist"):
            check(cfg)

    def test_main_writer_cannot_run_elsewhere_and_android_stays_push_only(self):
        for label, job in (("site", "build"), ("ios", "release"), ("windows", "build"), ("android", "release")):
            with self.subTest(workflow=label):
                cfg = self.mutated()
                cfg[label]["jobs"][job]["if"] = ("github.ref == 'refs/heads/main'"
                                                  if label == "android" else "github.ref != 'refs/heads/main'")
                with self.assertRaisesRegex(GateError, "main writer guard"):
                    check(cfg)

    def test_preview_keeps_tests_and_unsigned_windows_packaging(self):
        cfg = self.mutated()
        cfg["windows"]["jobs"]["preview"]["steps"] = [
            step for step in cfg["windows"]["jobs"]["preview"]["steps"] if step.get("run") != "npm test"
        ]
        with self.assertRaisesRegex(GateError, "same checks/tests"):
            check(cfg)

        cfg = self.mutated()
        jobs = cfg["windows"]["jobs"]["preview"]["steps"]
        step = next(step for step in jobs if "npx tauri build" in step.get("run", ""))
        step["run"] = step["run"].replace("false", "true")
        with self.assertRaisesRegex(GateError, "unsigned installer"):
            check(cfg)

    def test_extra_trigger_or_preview_publish_step_is_rejected(self):
        cfg = self.mutated()
        cfg["site"]["on"]["push"]["branches"].append("work-fixture")
        with self.assertRaisesRegex(GateError, "branches/paths changed"):
            check(cfg)

        cfg = self.mutated()
        cfg["site"]["jobs"]["preview"]["steps"].append({"run": "gh release create fixture"})
        with self.assertRaisesRegex(GateError, "no secret or publish"):
            check(cfg)


if __name__ == "__main__":
    unittest.main()
