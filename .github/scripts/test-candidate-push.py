"""Drive the all-platform admission step with real Git trees and simulated pushes."""
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

import candidate_push as gate


class PushTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        old = Path.cwd()
        os.chdir(tmp.name)
        self.addCleanup(os.chdir, old)
        self.git("init", "--quiet", "--initial-branch=main")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.before = self.commit("README.md", "old")

    def git(self, *args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def commit(self, file, content="changed"):
        if file:
            path = Path(file)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        self.git("add", ".")
        self.git("commit", "--quiet", "-m", "fixture")
        return self.git("rev-parse", "HEAD")

    def context(self, head, **kw):
        return {"GITHUB_EVENT_NAME": "push", "GITHUB_REPOSITORY": gate.REPO, "GITHUB_REF": gate.MAIN,
                "GITHUB_SHA": head, "GITHUB_ACTOR_ID": str(gate.OWNER_ID), "GITHUB_TRIGGERING_ACTOR": gate.OWNER, **kw}

    def event(self, head, **kw):
        return {"ref": gate.MAIN, "before": self.before, "after": head,
                "created": False, "deleted": False, "forced": False, "sender": {"id": gate.OWNER_ID},
                "repository": {"full_name": gate.REPO, "owner": {"id": gate.OWNER_ID}}, **kw}

    def decide(self, head, **kw):
        return gate.route_for_push(self.event(head, **kw), self.context(head))

    def test_exact_application_sha_and_shared_build_inputs(self):
        for file in ("windows/src/App.svelte", "ios/Sonar/App.swift", "android/app/Main.kt",
                     "shared/settings-profile-labels.ts", "updates/lyrics-rules.json"):
            with self.subTest(file=file):
                head = self.commit(file)
                self.assertEqual(self.decide(head, commits=[]), ("automatic", head))
                self.git("reset", "--hard", self.before)

    def test_non_app_paths_do_not_trigger_candidates_even_when_webhook_claims_otherwise(self):
        for file in ("docs/PLAN.md", "site/src/index.astro", "server/sonar/web.py",
                     ".github/workflows/release-candidates.yml", ".github/release-requests/windows.txt",
                     "updates/changelog.json", "ios/Sonar/README.md", "android/docs/pipeline.yml", "shared/readme.ts"):
            with self.subTest(file=file):
                head = self.commit(file)
                self.assertIsNone(self.decide(head, commits=[{"modified": ["ios/Sonar/App.swift"]}]))
                self.git("reset", "--hard", self.before)

    def test_multiple_commits_allowed_only_if_workflows_unchanged(self):
        self.commit("docs/NOTES.md")
        product = self.commit("android/app/Main.kt")
        self.assertEqual(self.decide(product), ("automatic", product))
        mixed = self.commit(".github/scripts/candidate_push.py")
        self.assertIsNone(self.decide(mixed))

    def test_requires_exact_repo_branch_event_actor_sender_after_and_checkout(self):
        head = self.commit("windows/src/App.svelte")
        for override in (
            {"GITHUB_EVENT_NAME": "pull_request"}, {"GITHUB_EVENT_NAME": "workflow_dispatch"},
            {"GITHUB_REPOSITORY": "someone/Sonar"}, {"GITHUB_REF": "refs/heads/dev"},
            {"GITHUB_ACTOR_ID": "999"}, {"GITHUB_TRIGGERING_ACTOR": "someone"},
            {"GITHUB_SHA": self.before}, {"GITHUB_SHA": ""},
        ):
            with self.subTest(context=override):
                self.assertIsNone(gate.route_for_push(self.event(head), self.context(head, **override)))
        for override in (
            {"sender": {"id": 999}}, {"sender": {}}, {"repository": {"full_name": "someone/Sonar"}},
            {"repository": {"full_name": gate.REPO, "owner": {"id": 999}}},
            {"ref": "refs/heads/dev"}, {"after": self.before}, {"before": "0" * 40}, {"before": head},
            {"forced": True}, {"created": True}, {"deleted": True}, {"forced": "false"},
        ):
            with self.subTest(event=override):
                self.assertIsNone(self.decide(head, **override))
        self.git("checkout", "--detach", self.before)
        self.assertIsNone(self.decide(head))

    def test_rewind_and_sibling_are_rejected_even_when_payload_says_fast_forward(self):
        main = self.commit("ios/Sonar/A.swift")
        tip = self.commit("ios/Sonar/B.swift")
        self.git("checkout", "--detach", self.before)
        sibling = self.commit("windows/src/App.svelte")
        self.assertIsNone(self.decide(sibling, before=tip))
        self.git("checkout", "--detach", main)
        self.assertIsNone(self.decide(main, before=tip))

    def test_exact_marker_only_is_for_the_new_sha(self):
        head = self.commit(gate.REQUEST, self.before + "\n")
        self.assertEqual(self.decide(head), ("request", head))
        next_head = self.commit("docs/NOTES.md")
        self.assertIsNone(self.decide(next_head))
        self.assertIsNone(self.decide(next_head, before=head))

    def test_marker_rejects_bad_contents_mixed_commits_and_symlink(self):
        for content in ("", "b" * 40 + "\n", self.before + "\r\n", self.before + "\nmore"):
            with self.subTest(content=content):
                head = self.commit(gate.REQUEST, content)
                self.assertIsNone(self.decide(head))
                self.git("reset", "--hard", self.before)
        old = self.commit("windows/src/App.svelte")
        head = self.commit(gate.REQUEST, old + "\n")
        self.assertIsNone(self.decide(head))
        self.git("reset", "--hard", self.before)
        marker = Path(gate.REQUEST)
        marker.parent.mkdir(parents=True, exist_ok=True)
        marker.symlink_to(self.before + "\n")
        self.assertIsNone(self.decide(self.commit(None)))

    def test_macos_marker_only_and_not_cross_platform(self):
        head = self.commit(gate.MAC_REQUEST, self.before + "\n")
        self.assertEqual(gate.route_for_push(self.event(head), self.context(head), macos=True), ("request", head))
        self.assertIsNone(self.decide(head))
        for path in (gate.REQUEST, ".github/release-requests/windows.txt", "windows/src/Player.ts"):
            with self.subTest(path=path):
                self.git("reset", "--hard", self.before)
                head = self.commit(path, self.before + "\n")
                self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))

    def test_macos_rejects_bad_owner_event_ref_and_head(self):
        head = self.commit(gate.MAC_REQUEST, self.before + "\n")
        for override in ({"GITHUB_ACTOR_ID": "999"}, {"GITHUB_TRIGGERING_ACTOR": "other"},
                         {"GITHUB_REPOSITORY": "someone/Sonar"}, {"GITHUB_REF": "refs/heads/dev"},
                         {"GITHUB_EVENT_NAME": "pull_request"}, {"GITHUB_SHA": self.before}):
            with self.subTest(context=override):
                self.assertIsNone(gate.route_for_push(self.event(head), self.context(head, **override), macos=True))
        for override in ({"sender": {"id": 999}}, {"after": self.before}, {"forced": True},
                         {"created": True}, {"deleted": True}, {"ref": "refs/heads/dev"},
                         {"repository": {"full_name": gate.REPO, "owner": {"id": 999}}}):
            with self.subTest(event=override):
                self.assertIsNone(gate.route_for_push(self.event(head, **override), self.context(head), macos=True))
        self.git("checkout", "--detach", self.before)
        self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))

    def test_macos_rejects_bad_contents_mode_mixed_and_multiple_commits(self):
        for content in ("", "b" * 40 + "\n", self.before + "\r\n", self.before + "\nmore"):
            with self.subTest(content=content):
                head = self.commit(gate.MAC_REQUEST, content)
                self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))
                self.git("reset", "--hard", self.before)
        old = self.commit("windows/src/Player.ts")
        head = self.commit(gate.MAC_REQUEST, old + "\n")
        self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))
        self.git("reset", "--hard", self.before)
        Path("README.md").write_text("changed")
        head = self.commit(gate.MAC_REQUEST, self.before + "\n")
        self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))
        self.git("reset", "--hard", self.before)
        marker = Path(gate.MAC_REQUEST)
        marker.parent.mkdir(parents=True, exist_ok=True)
        marker.symlink_to(self.before + "\n")
        head = self.commit(None)
        self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))
        self.git("reset", "--hard", self.before)
        marker.parent.mkdir(parents=True, exist_ok=True)
        marker.write_text(self.before + "\n")
        marker.chmod(0o755)
        head = self.commit(None)
        self.assertIsNone(gate.route_for_push(self.event(head), self.context(head), macos=True))

    def test_macos_cli_outputs_only_explicit_owner_request(self):
        head = self.commit(gate.MAC_REQUEST, self.before + "\n")
        self.assertEqual(self.invoke(head, "", macos=True), (f"source={head}\nmode=request\n", ""))
        self.assertEqual(self.invoke(head, "1"), ("", ""))

    def invoke(self, head, access, *, macos=False):
        env = os.environ | self.context(head) | {"SONAR_ENFORCE_BUILD_ACCESS": access,
                "GITHUB_OUTPUT": "output", "GITHUB_EVENT_PATH": "event", "GITHUB_STEP_SUMMARY": "summary"}
        Path("event").write_text(json.dumps(self.event(head)))
        for name in ("summary", "output"):
            Path(name).unlink(missing_ok=True)
        subprocess.run(["python3", gate.__file__] + (["--macos"] if macos else []), env=env, check=True, capture_output=True, text=True)
        return tuple(Path(name).read_text() if Path(name).exists() else "" for name in ("output", "summary"))

    def test_actions_output_and_rollout_stopper(self):
        product = self.commit("ios/Sonar/Player.swift")
        self.assertEqual(self.invoke(product, "1"), (f"source={product}\nmode=automatic\n", ""))
        for value in ("", "true", "0"):
            output, summary = self.invoke(product, value)
            self.assertEqual(output, "")
            self.assertIn("SONAR_ENFORCE_BUILD_ACCESS=1", summary)
            self.assertIn("all.txt", summary)
        Path("event").unlink(missing_ok=True)
        Path("summary").unlink(missing_ok=True)
        self.git("reset", "--hard", self.before)
        marker = self.commit(gate.REQUEST, self.before + "\n")
        self.assertEqual(self.invoke(marker, ""), (f"source={marker}\nmode=request\n", ""))


if __name__ == "__main__":
    unittest.main()
