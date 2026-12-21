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
        self.assertEqual(check(self.workflows), 900)

    def test_shared_settings_profile_triggers_windows_and_site_without_widening_branches(self):
        triggers = POLICY["_triggers"]
        path = "shared/settings-profile-codec.ts"
        for label in ("windows", "site"):
            with self.subTest(workflow=label):
                workflow = self.workflows[label]
                for ref in (POLICY["MAIN"], POLICY["DEV"]):
                    self.assertTrue(triggers(workflow, "push", ref, path))
                    self.assertFalse(triggers(workflow, "push", ref, "shared/unrelated.ts"))
                self.assertFalse(triggers(workflow, "push", POLICY["WORK"], path))

                cfg = self.mutated()
                cfg[label]["on"]["push"]["paths"].remove("shared/settings-profile*.ts")
                with self.assertRaisesRegex(GateError, f"{label}: push branches/paths changed"):
                    check(cfg)
        changelog = "updates/changelog.json"
        self.assertFalse(triggers(self.workflows["windows"], "push", POLICY["MAIN"], changelog))
        self.assertTrue(triggers(self.workflows["site"], "push", POLICY["MAIN"], changelog))

    def test_client_checks_marker_never_selects_a_publication_job(self):
        marker = POLICY["CLIENT_CHECKS"]
        for label in POLICY["CLIENTS"]:
            with self.subTest(workflow=label):
                workflow = self.workflows[label]
                writer = workflow["jobs"][POLICY["WRITERS"][label]]
                for ref in (POLICY["MAIN"], POLICY["DEV"]):
                    self.assertTrue(POLICY["_triggers"](workflow, "push", ref, marker))
                    self.assertFalse(POLICY["_eligible"](writer, "push", ref, True))
                for event, ref in (("push", POLICY["WORK"]), ("pull_request", POLICY["PULL"])):
                    self.assertFalse(POLICY["_triggers"](workflow, event, ref, marker))

    def test_site_preview_cannot_share_publication_queue(self):
        for group, cancel in (("site", "false"), (POLICY["SITE_GROUP"], "true")):
            with self.subTest(group=group, cancel_in_progress=cancel):
                cfg = self.mutated()
                cfg["site"]["concurrency"] = {"group": group, "cancel-in-progress": cancel}
                with self.assertRaisesRegex(GateError, "must not share the main publication queue"):
                    check(cfg)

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

    def test_main_writer_cannot_run_elsewhere_or_without_explicit_client_opt_in(self):
        for label, job in POLICY["WRITERS"].items():
            for guard in ("github.ref != 'refs/heads/main'", POLICY["MAIN_ONLY"]):
                if label == "site" and guard == POLICY["MAIN_ONLY"]:
                    continue
                with self.subTest(workflow=label, guard=guard):
                    cfg = self.mutated()
                    cfg[label]["jobs"][job]["if"] = guard
                    with self.assertRaisesRegex(GateError, "main writer guard"):
                        check(cfg)

    def test_unapproved_push_to_main_never_publishes_any_client(self):
        eligible = POLICY["_eligible"]
        main = POLICY["MAIN"]
        for label in POLICY["CLIENTS"]:
            with self.subTest(workflow=label):
                writer = POLICY["WRITERS"][label]
                job = self.workflows[label]["jobs"][writer]
                for publish in (False, True):
                    self.assertFalse(eligible(job, "push", main, publish))
                self.assertFalse(eligible(job, "workflow_dispatch", POLICY["DEV"], True))
                self.assertTrue(eligible(job, "workflow_dispatch", main, True))

                cfg = self.mutated()
                cfg[label]["jobs"][writer]["if"] = f"github.event_name == 'push' && {POLICY['MAIN_ONLY']}"
                with self.assertRaisesRegex(GateError, "main writer guard"):
                    check(cfg)

        preview = self.workflows["windows"]["jobs"]["preview"]
        self.assertTrue(eligible(preview, "push", main))
        self.assertTrue(eligible(preview, "workflow_dispatch", main, False))
        self.assertFalse(eligible(preview, "workflow_dispatch", main, True))

    def test_verified_owner_push_stages_only_windows_without_any_release_side_effects(self):
        main = POLICY["MAIN"]
        jobs = self.workflows["windows"]["jobs"]
        writer = jobs["build"]
        preview = jobs["preview"]
        latest = next(step for step in writer["steps"] if "gh release upload windows-latest" in step.get("run", ""))
        announce = POLICY["_client_announcement"]("windows", writer)
        for route in ("request",):
            with self.subTest(route=route):
                self.assertTrue(POLICY["_eligible"](writer, "push", main, route=route))
                self.assertFalse(POLICY["_eligible"](preview, "push", main, route=route))
                self.assertFalse(POLICY["_eligible"](writer, "push", POLICY["DEV"], route=route))
                self.assertFalse(POLICY["_windows_latest_eligible"](writer, latest, "push", main, True, True, True, route))
                self.assertFalse(POLICY["_announcement_eligible"]("windows", writer, announce, "push", main, True, True, True, route))
                for label in ("ios", "android"):
                    self.assertFalse(POLICY["_eligible"](self.workflows[label]["jobs"]["release"], "push", main, route=route))
        for route in ("automatic", "not-a-route"):
            self.assertFalse(POLICY["_eligible"](writer, "push", main, route=route))

    def test_windows_gate_cannot_enable_old_standalone_auto_candidate(self):
        cfg = self.mutated()
        cfg["windows"]["jobs"]["request"]["steps"][1]["env"]["AUTO_CANDIDATE"] = "1"
        with self.assertRaisesRegex(GateError, "explicit request"):
            check(cfg)

    def test_all_automatic_candidates_require_build_access_in_packaging_step(self):
        for label, (job_name, _, _) in POLICY["ACCESS_STEPS"].items():
            with self.subTest(label=label):
                cfg = self.mutated()
                step = next(s for s in cfg[label]["jobs"][job_name]["steps"]
                            if POLICY["ACCESS_ENV"] in s.get("env", {}))
                step["run"] = step["run"].replace('"$SONAR_ENFORCE_BUILD_ACCESS" != "1"', "false")
                with self.assertRaisesRegex(GateError, "compile with build access enabled"):
                    check(cfg)

    def test_announce_without_publish_is_never_eligible(self):
        eligible = POLICY["_announcement_eligible"]
        main = POLICY["MAIN"]
        for label in POLICY["CLIENTS"]:
            with self.subTest(workflow=label):
                job = self.workflows[label]["jobs"][POLICY["WRITERS"][label]]
                post = POLICY["_client_announcement"](label, job)
                self.assertFalse(eligible(label, job, post, "workflow_dispatch", main, False, True, True))
                self.assertFalse(eligible(label, job, post, "push", main, True, True, True))
                self.assertFalse(eligible(label, job, post, "workflow_dispatch", main, True, False, True))
                self.assertTrue(eligible(label, job, post, "workflow_dispatch", main, True, True, True))
                self.assertFalse(eligible(label, job, post, "workflow_dispatch", main, True, True, False))

    def test_announce_step_cannot_drop_its_own_opt_in(self):
        for label in POLICY["CLIENTS"]:
            with self.subTest(workflow=label):
                cfg = self.mutated()
                job = cfg[label]["jobs"][POLICY["WRITERS"][label]]
                post = POLICY["_client_announcement"](label, job)
                post["if"] = post["if"].replace(" && inputs.announce == true", "").replace("inputs.announce == true", "true")
                with self.assertRaisesRegex(GateError, "server announcement must require explicit announce"):
                    check(cfg)

    def test_manual_client_inputs_cannot_default_to_true(self):
        for label in POLICY["CLIENTS"]:
            for key in ("publish", "announce", "refresh_latest", "require_build_access"):
                with self.subTest(workflow=label, input=key):
                    cfg = self.mutated()
                    cfg[label]["on"]["workflow_dispatch"]["inputs"][key]["default"] = "true"
                    with self.assertRaisesRegex(GateError, f"{label}: {key} must be a boolean defaulting to false"):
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

    def test_windows_candidate_never_moves_fallback_without_opt_in(self):
        workflow = self.workflows["windows"]
        job = workflow["jobs"]["build"]
        alias = next(step for step in job["steps"] if "gh release upload windows-latest" in step.get("run", ""))
        gate = POLICY["_windows_latest_eligible"]
        for event, ref, publish, latest, ready, outcome in (
            ("workflow_dispatch", POLICY["MAIN"], True, False, True, False),
            ("workflow_dispatch", POLICY["MAIN"], True, True, True, True),
            ("workflow_dispatch", POLICY["MAIN"], True, True, False, False),
            ("workflow_dispatch", POLICY["MAIN"], False, True, True, False),
            ("workflow_dispatch", POLICY["DEV"], True, True, True, False),
            ("push", POLICY["MAIN"], True, True, True, False),
        ):
            self.assertEqual(gate(job, alias, event, ref, publish, latest, ready), outcome)
        cfg = self.mutated()
        step = next(s for s in cfg["windows"]["jobs"]["build"]["steps"] if "gh release upload windows-latest" in s.get("run", ""))
        step["if"] = "steps.ver.outputs.release == 'true'"
        with self.assertRaisesRegex(GateError, "latest alias requires its own explicit opt-in"):
            check(cfg)

    def test_mobile_candidate_never_moves_fallback_or_releases_an_unexpected_sha(self):
        for label in ("ios", "android"):
            with self.subTest(workflow=label):
                job = self.workflows[label]["jobs"]["release"]
                eligible = POLICY["_eligible"]
                self.assertTrue(eligible(job, "workflow_dispatch", POLICY["MAIN"], True))
                self.assertFalse(eligible(job, "workflow_dispatch", POLICY["MAIN"], True, matches_sha=False))
                cfg = self.mutated()
                step = POLICY["_mobile_candidate"](label, cfg[label]["jobs"]["release"])
                step["if"] = step["if"].replace(" && inputs.refresh_latest == true", "")
                with self.assertRaisesRegex(GateError, "latest alias requires its own explicit opt-in"):
                    check(cfg)
                cfg = self.mutated()
                candidate = next(s for s in cfg[label]["jobs"]["release"]["steps"] if s.get("id") == "candidate")
                candidate["run"] = candidate["run"].replace("--prerelease --latest=false", "--latest=true")
                with self.assertRaisesRegex(GateError, "candidate must retain signing"):
                    check(cfg)

    def test_build_access_requires_explicit_one_on_candidate_packaging_only(self):
        for label, (job_name, _, _) in POLICY["ACCESS_STEPS"].items():
            with self.subTest(workflow=label):
                cfg = self.mutated()
                job = cfg[label]["jobs"][job_name]
                key = POLICY["ACCESS_ENV"]
                step = next(s for s in job["steps"] if key in s.get("env", {}))
                step["env"][key] = "1"
                with self.assertRaisesRegex(GateError, "requires an explicit 1 on candidate builds only"):
                    check(cfg)

                cfg = self.mutated()
                cfg[label]["jobs"][job_name].setdefault("env", {})[key] = "1"
                with self.assertRaisesRegex(GateError, "scoped to one packaging step"):
                    check(cfg)

        cfg = self.mutated()
        job = cfg["ios"]["jobs"]["build"]
        step = next(s for s in job["steps"] if POLICY["ACCESS_ENV"] in s.get("env", {}))
        step["env"][POLICY["ACCESS_ENV"]] = "${{ " + POLICY["ACCESS_FLAG"] + " }}"
        with self.assertRaisesRegex(GateError, "candidate builds only"):
            check(cfg)

    def test_ios_build_access_is_passed_and_verified_in_the_archive(self):
        cfg = self.mutated()
        job = cfg["ios"]["jobs"]["build"]
        step = next(s for s in job["steps"] if POLICY["ACCESS_ENV"] in s.get("env", {}))
        step["run"] = step["run"].replace("Print :SonarEnforceBuildAccess", "Print :OtherKey")
        with self.assertRaisesRegex(GateError, "pass and verify build access"):
            check(cfg)

    def test_mobile_candidate_does_not_refresh_latest_without_opt_in(self):
        for label in ("ios", "android"):
            with self.subTest(workflow=label):
                job = self.workflows[label]["jobs"]["release"]
                alias = POLICY["_mobile_candidate"](label, job)
                gate = POLICY["_mobile_latest_eligible"]
                for event, ref, publish, latest, ready, outcome in (
                    ("workflow_dispatch", POLICY["MAIN"], True, False, True, False),
                    ("workflow_dispatch", POLICY["MAIN"], True, True, True, True),
                    ("workflow_dispatch", POLICY["MAIN"], True, True, False, False),
                    ("workflow_dispatch", POLICY["MAIN"], False, True, True, False),
                    ("workflow_dispatch", POLICY["DEV"], True, True, True, False),
                    ("push", POLICY["MAIN"], True, True, True, False),
                ):
                    self.assertEqual(gate(label, job, alias, event, ref, publish, latest, ready), outcome)

                cfg = self.mutated()
                alias = POLICY["_mobile_candidate"](label, cfg[label]["jobs"]["release"])
                alias["if"] = "true"
                with self.assertRaisesRegex(GateError, "latest alias requires its own explicit opt-in"):
                    check(cfg)

    def test_mobile_alias_and_announcement_never_bypass_sha_or_android_key(self):
        for label in ("ios", "android"):
            with self.subTest(workflow=label):
                job = self.workflows[label]["jobs"]["release"]
                alias = POLICY["_mobile_candidate"](label, job)
                post = POLICY["_client_announcement"](label, job)
                latest = POLICY["_mobile_latest_eligible"]
                announce = POLICY["_announcement_eligible"]
                args = (label, job, "workflow_dispatch", POLICY["MAIN"], True, True, True)
                self.assertFalse(latest(*args[:2], alias, *args[2:], matches_sha=False))
                self.assertFalse(announce(*args[:2], post, *args[2:], matches_sha=False))
                self.assertEqual(latest(*args[:2], alias, *args[2:], has_key=False), label == "ios")
                self.assertEqual(announce(*args[:2], post, *args[2:], has_key=False), label == "ios")
                cfg = self.mutated()
                candidate = next(s for s in cfg[label]["jobs"]["release"]["steps"] if s.get("id") == "candidate")
                candidate["env"]["CANDIDATE_ONLY"] = "false"
                with self.assertRaisesRegex(GateError, "guarded release job"):
                    check(cfg)

    def test_mobile_candidate_never_becomes_github_latest(self):
        for label in ("ios", "android"):
            with self.subTest(workflow=label):
                cfg = self.mutated()
                step = next(s for s in cfg[label]["jobs"]["release"]["steps"] if s.get("id") == "candidate")
                step["run"] = step["run"].replace("--latest=false", "--latest=true")
                with self.assertRaisesRegex(GateError, "candidate must retain signing, SHA binding and prerelease-only creation"):
                    check(cfg)

    def test_windows_candidate_sha_and_signatures_are_kept(self):
        cfg = self.mutated()
        step = next(s for s in cfg["windows"]["jobs"]["build"]["steps"] if s.get("id") == "target")
        step["run"] = 'echo "unchecked"'
        with self.assertRaisesRegex(GateError, "validate SHA before setup"):
            check(cfg)
        cfg = self.mutated()
        step = next(s for s in cfg["windows"]["jobs"]["build"]["steps"] if 'gh release create "$TAG"' in s.get("run", ""))
        step["run"] = step["run"].replace("--latest=false", "--latest=true")
        with self.assertRaisesRegex(GateError, "never become GitHub Latest"):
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
