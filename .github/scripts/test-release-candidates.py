"""Офлайн-контракт точки входа, повторов и пакетов обычных входящих."""
import copy
import hashlib
import json
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier, Lock
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import yaml

import release_candidates as r

SHA = 'a' * 40
OTHER = 'b' * 40


def run(platform="windows", **override):
    return {"id": 123, "event": "workflow_dispatch", "head_sha": SHA, "head_branch": "main",
            "path": f".github/workflows/{platform}.yml", "display_title": f"Sonar candidate {SHA}",
            "repository": {"full_name": r.REPO}, "head_repository": {"full_name": r.REPO},
            "run_number": 10, "run_attempt": 1, "status": "completed", "conclusion": "success", **override}


def result(platform, known=(), posts=None, state=None, current=SHA, *, reads=None, verifies=None, enforced=False):
    calls = []
    state = list(state) if state is not None else [run(platform)]
    def api(path, data=None, **_):
        calls.append((path, data))
        if "/runs?" in path:
            return {"total_count": len(known), "workflow_runs": list(known)}
        if path == "git/ref/heads/main":
            return {"object": {"sha": current}}
        if path.endswith("/dispatches"):
            return {"workflow_run_id": 123}
        if path.endswith("/rerun"):
            return {}
        if path == "actions/runs/123":
            return state.pop(0)
        raise AssertionError(path)
    def verify(p, tag, sha, keys):
        if verifies is not None:
            verifies.append((p, tag, sha))
        return tag
    with patch.object(r, "api", side_effect=api), patch.object(r.time, "sleep"), \
            patch.object(r.time, "monotonic", return_value=0), patch.object(r, "verify_candidate", side_effect=verify):
        try:
            return r.prepare(platform, SHA, [], {}, 32, "1.2.0", enforced)
        finally:
            if posts is not None:
                posts.extend((p,d) for p,d in calls if d is not None)
            if reads is not None:
                reads.extend(p for p,d in calls if d is None and p.startswith("actions/runs/"))


class Routing(unittest.TestCase):
    def test_all_platforms_use_safe_payload_and_own_number(self):
        for p in r.PLATFORMS:
            calls = []
            self.assertEqual(result(p, posts=calls), "windows-v1.2.0+10" if p=="windows" else f"{p}-build-32")
            self.assertEqual(calls, [(f"actions/workflows/{p}.yml/dispatches", {"ref":"main",
                "return_run_details": True, "inputs": {"expected_sha":SHA,"publish":"true","announce":"false","refresh_latest":"false"}})])
    def test_automatic_dispatch_uses_access_title_and_exact_safe_inputs(self):
        for p in r.PLATFORMS:
            with self.subTest(platform=p):
                calls = []
                state = [run(p, display_title=r.candidate_title(SHA, True))]
                result(p, posts=calls, state=state, enforced=True)
                self.assertEqual(calls, [(f"actions/workflows/{p}.yml/dispatches", {"ref": "main",
                    "return_run_details": True, "inputs": {"expected_sha": SHA, "publish": "true",
                    "announce": "false", "refresh_latest": "false", "require_build_access": "true"}})])
                with self.assertRaises(ValueError):
                    result(p, state=[run(p)], enforced=True)

    def test_automatic_retry_only_restarts_an_enforced_candidate(self):
        calls = []
        bad = run(conclusion="failure")
        with self.assertRaisesRegex(ValueError, "не перезапущен"):
            result("windows", [bad], calls, enforced=True)
        self.assertEqual(calls, [])
        enforced = {**bad, "display_title": r.candidate_title(SHA, True)}
        end = {**enforced, "run_attempt": 2, "conclusion": "success"}
        self.assertEqual(result("windows", [enforced], calls, [end], enforced=True), "windows-v1.2.0+10")
        self.assertEqual(calls, [("actions/runs/123/rerun", {})])

    def test_access_mode_cannot_change_after_new_run_metadata_is_confirmed(self):
        calls = []
        started = run("android", status="in_progress", conclusion=None,
                      display_title=r.candidate_title(SHA, True))
        with self.assertRaisesRegex(ValueError, "не соответствуют"):
            result("android", posts=calls, state=[started, run("android")], enforced=True)
        self.assertEqual(len(calls), 1)

    def test_reuses_in_progress_or_finished(self):
        for status in ("queued","in_progress","completed"):
            calls = []
            result("windows",[run(status=status)],calls)
            self.assertEqual(calls,[])
    def test_failed_run_keeps_sha_and_number_after_main_moved(self):
        calls = []
        bad = run(conclusion="failure")
        self.assertEqual(result("windows", [bad], calls, [bad,run(run_attempt=2)],current=OTHER), "windows-v1.2.0+10")
        self.assertEqual(calls,[("actions/runs/123/rerun",{})])
    def test_drift_never_uses_another_sha(self):
        calls=[]
        with self.assertRaises(ValueError):
            result("ios", posts=calls, current=OTHER)
        self.assertEqual(calls,[])
        with self.assertRaises(ValueError):
            result("ios",state=[run("ios",head_sha=OTHER)])
    def test_failed_child_is_not_success(self):
        with self.assertRaises(ValueError):
            result("ios",state=[run("ios",conclusion="cancelled")])
    def test_ios_no_mac_retries_same_run_once(self):
        failed = run("ios", conclusion="failure")
        posts = []
        with patch.object(r, "ios_failure", return_value=("нет Mac", "actions/jobs/456/rerun")):
            tag = result("ios", posts=posts, state=[failed, failed, run("ios", run_attempt=2)])
            self.assertEqual(tag, "ios-build-32")
            self.assertEqual(posts[1:], [("actions/jobs/456/rerun", {})])
            posts.clear()
            with self.assertRaisesRegex(r.CandidateRunError, "нет Mac"):
                result("ios", posts=posts, state=[failed, dict(failed, run_attempt=2)])
            self.assertEqual(posts[1:], [("actions/jobs/456/rerun", {})])

    def test_ios_retry_requires_unassigned_mac_and_skipped_release(self):
        jobs = [{"name": "translations", "conclusion": "success"},
                {"name": "release", "conclusion": "skipped"},
                {"name": "test", "conclusion": "success"},
                {"id": 456, "name": "build", "conclusion": "cancelled", "steps": [], "runner_id": 0, "runner_name": ""}]
        page = {"total_count": 4, "jobs": jobs}
        with patch.object(r, "api", return_value=page) as api:
            self.assertEqual(r.ios_failure(123, 1)[1], "actions/jobs/456/rerun")
            api.assert_called_once_with("actions/runs/123/attempts/1/jobs")
            with patch.dict(jobs[2], dict(jobs[3], name="test", id=789)):
                self.assertEqual(r.ios_failure(123, 1)[1], "actions/runs/123/rerun")
            for idx, changes in [(3, {"id": None}), (3, {"runner_id": 42}), (3, {"steps": [{}]}),
                                 (1, {"conclusion": "success"}), (2, {"conclusion": "failure"}),
                                 (0, {"conclusion": "cancelled"})]:
                with patch.dict(jobs[idx], changes):
                    self.assertFalse(r.ios_failure(123, 1)[1])
            jobs.pop()
            self.assertFalse(r.ios_failure(123, 1)[1])

    def test_ios_test_failure_report_includes_link_without_retry(self):
        posts = []
        with patch.object(r, "ios_failure", return_value=("тесты iOS", None)):
            with self.assertRaisesRegex(r.CandidateRunError, "actions/runs/123.*тесты iOS"):
                result("ios", posts=posts, state=[run("ios", conclusion="failure")])
        self.assertEqual(len(posts), 1)

    def test_confirmed_run_number_cannot_change(self):
        started = run("windows", status="in_progress", conclusion=None)
        with self.assertRaisesRegex(ValueError, "номер подтвержденного"):
            result("windows", state=[started, run("windows", run_number=11)])

    def test_unrelated_or_ambiguous_runs(self):
        for field in ("path","head_branch","head_sha","event","display_title"):
            self.assertFalse(r.identity("ios",SHA,run("ios",**{field:"other"})))
        with self.assertRaises(ValueError):
            result("android", [run("android"),run("android")])
    def test_new_dispatch_rereads_same_id_until_exact_then_verifies_once(self):
        for p in r.PLATFORMS:
            with self.subTest(platform=p):
                posts, reads, verified = [], [], []
                state = [
                    {"id": 123, "status": "requested", "head_sha": OTHER},
                    run(p, status="queued", conclusion=None, head_sha=OTHER, display_title="Provisional"),
                    run(p, status="in_progress", conclusion=None),
                    run(p),
                ]
                tag = "windows-v1.2.0+10" if p == "windows" else f"{p}-build-32"
                self.assertEqual(result(p, posts=posts, state=state, reads=reads, verifies=verified), tag)
                self.assertEqual(reads, ["actions/runs/123"] * len(state))
                self.assertEqual([path for path, _ in posts], [f"actions/workflows/{p}.yml/dispatches"])
                self.assertEqual(verified, [(p, tag, SHA)])

    def test_identification_grace_exhausted_does_not_verify_or_redispatch(self):
        posts, reads, verified = [], [], []
        stale = run("ios", status="queued", conclusion=None, head_sha=OTHER, display_title="Provisional")
        state = [stale] * 5 + [run("ios")]
        with self.assertRaisesRegex(r.PendingRunMetadataError, "ещё не подтверждены"):
            result("ios", posts=posts, state=state, reads=reads, verifies=verified)
        self.assertEqual(reads, ["actions/runs/123"] * 5)
        self.assertEqual([path for path, _ in posts], ["actions/workflows/ios.yml/dispatches"])
        self.assertEqual(verified, [])

    def test_hard_conflicts_and_completed_wrong_do_not_get_grace(self):
        for override in (
            {"id": 124}, {"repository": {"full_name": "other/Sonar"}},
            {"head_repository": {"full_name": "other/Sonar"}}, {"path": ".github/workflows/preview.yml"},
            {"event": "push"}, {"head_branch": "dev"}, {"status": "unknown"},
            {"head_sha": OTHER, "status": "completed"}, {"display_title": "wrong", "status": "completed"},
            {"run_number": 0, "status": "completed"}, {"status": "completed", "conclusion": None},
        ):
            with self.subTest(override=override):
                posts, reads, verified = [], [], []
                first = run("ios", **({"status": "queued"} | override))
                with self.assertRaisesRegex(ValueError, "не соответствуют"):
                    result("ios", posts=posts, state=[first, run("ios")], reads=reads, verifies=verified)
                self.assertEqual(reads, ["actions/runs/123"])
                self.assertEqual(len(posts), 1)
                self.assertEqual(verified, [])

    def test_no_grace_after_confirmation_or_reusing_existing_run(self):
        for known, initial in (((), [run("ios", status="queued")]), ([run("ios", status="queued")], [])):
            with self.subTest(known=known):
                posts, reads, verified = [], [], []
                state = initial + [run("ios", status="in_progress", head_sha=OTHER), run("ios")]
                with self.assertRaisesRegex(ValueError, "не соответствуют"):
                    result("ios", known, posts, state, reads=reads, verifies=verified)
                self.assertEqual(len(reads), len(initial) + 1)
                self.assertEqual(len(posts), 0 if known else 1)
                self.assertEqual(verified, [])

    def test_no_rerun_with_incomplete_existing_terminal_metadata(self):
        for existing in (run("ios", conclusion=None), run("ios", run_attempt=0, conclusion="failure")):
            posts, reads = [], []
            with self.assertRaisesRegex(ValueError, "не соответствуют"):
                result("ios", [existing], posts=posts, reads=reads)
            self.assertEqual(posts, [])
            self.assertEqual(reads, [])

    def test_uncertain_dispatch_is_not_repeated(self):
        def api(path, data=None):
            if "/runs?" in path:
                return {"total_count": 0, "workflow_runs": []}
            if path == "git/ref/heads/main":
                return {"object": {"sha": SHA}}
            raise TimeoutError("dispatch result unknown")
        with patch.object(r, "api", side_effect=api) as mock_api:
            with self.assertRaises(TimeoutError):
                r.prepare("ios", SHA, [], {}, 32, "1.2.0")
        self.assertEqual(len([c for c in mock_api.call_args_list if len(c.args) == 2]), 1)
        self.assertEqual(mock_api.call_count, 3)

    def test_existing_exact_tag_no_write(self):
        with patch.object(r,"api",side_effect=AssertionError), patch.object(r,"verify_candidate",return_value="matched") as verify:
            self.assertEqual(r.prepare("ios",SHA,["ios-latest","android-build-32","ios-build-32"],{},32,"1.2.0"),"matched")
            verify.assert_called_once_with("ios","ios-build-32",SHA,{})


    def test_automatic_existing_tag_requires_exact_access_run_provenance(self):
        for p in r.PLATFORMS:
            tag = "windows-v1.2.0+10" if p == "windows" else f"{p}-build-32"
            exact = run(p, display_title=r.candidate_title(SHA, True))
            for known in ([], [run(p)], [{**exact, "conclusion": "failure"}],
                          [{**exact, "run_number": 11}] if p == "windows" else []):
                with self.subTest(p=p, known=known), patch.object(r, "api", return_value={
                        "total_count": len(known), "workflow_runs": known}) as api, patch.object(r, "verify_candidate") as verify:
                    with self.assertRaises(r.IncompleteCandidateError):
                        r.prepare(p, SHA, [tag], {}, 32, "1.2.0", True)
                    api.assert_called_once()
                    verify.assert_not_called()
            with patch.object(r, "api", side_effect=[{"total_count": 1, "workflow_runs": [exact]}, exact]) as api, \
                    patch.object(r, "verify_candidate", return_value=tag) as verify:
                self.assertEqual(r.prepare(p, SHA, [tag], {}, 32, "1.2.0", True), tag)
                self.assertTrue(all(len(c.args) == 1 for c in api.call_args_list))
                verify.assert_called_once_with(p, tag, SHA, {})

    def test_existing_incomplete_tag_is_not_overwritten_or_replaced(self):
        tag = "windows-v1.2.0+10"
        with patch.object(r, "api", side_effect=AssertionError), \
                patch.object(r, "verify_candidate", side_effect=ValueError("нет файла")):
            with self.assertRaises(r.IncompleteCandidateError) as out:
                r.prepare("windows", SHA, [tag], {}, 32, "1.2.0")
            self.assertEqual(out.exception.tag, tag)


class Entrypoint(unittest.TestCase):
    def test_group_really_starts_three_and_fails_if_only_two_are_ready(self):
        for broken in (None, "ios"):
            barrier = Barrier(3)
            lock = Lock()
            seen = []
            def prepare(platform, sha, tags, keys, build, version, require_build_access):
                with lock:
                    seen.append((platform, sha, build, require_build_access))
                barrier.wait(timeout=3)
                if platform == broken:
                    raise RuntimeError("сборка не завершена")
                return platform + "-ready"
            with TemporaryDirectory() as tmp:
                summary = Path(tmp)/"summary"
                env = {"GITHUB_SHA": SHA, "GITHUB_REPOSITORY": r.REPO, "GITHUB_REF": "refs/heads/main",
                       "GITHUB_EVENT_NAME": "push", "SONAR_CANDIDATE_PUSH_MODE": "automatic",
                       "GITHUB_STEP_SUMMARY": str(summary)}
                with patch.dict(r.os.environ,env), patch.object(r,"command",side_effect=[SHA,"","32"]), \
                        patch.object(r.update_keys,"artifact_keys",return_value={"test":1}), \
                        patch.object(r,"prepare",side_effect=prepare):
                    self.assertEqual(r.main(), int(broken is not None))
                self.assertEqual(set(seen),{(p, SHA, 32, True) for p in r.PLATFORMS})
                self.assertEqual("не подтвержден" in summary.read_text(), broken is not None)
    def test_summary_distinguishes_unconfirmed_metadata_from_failed_child(self):
        def prepare(platform, *_):
            if platform == "ios":
                raise r.PendingRunMetadataError("https://github.com/" + r.REPO + "/actions/runs/123")
            if platform == "android":
                raise ValueError("cancelled")
            return "windows-ready"
        with TemporaryDirectory() as tmp:
            summary = Path(tmp)/"summary"
            env = {"GITHUB_SHA": SHA, "GITHUB_REPOSITORY": r.REPO, "GITHUB_REF": "refs/heads/main",
                   "GITHUB_EVENT_NAME": "workflow_dispatch", "SONAR_CANDIDATE_PUSH_MODE": "",
                   "GITHUB_STEP_SUMMARY": str(summary)}
            with patch.dict(r.os.environ, env), patch.object(r, "command", side_effect=[SHA, "", "32"]), \
                    patch.object(r.update_keys, "artifact_keys", return_value={"test": 1}), \
                    patch.object(r, "prepare", side_effect=prepare):
                self.assertEqual(r.main(), 1)
            report = summary.read_text()
            self.assertIn("ios: [запуск](https://github.com/" + r.REPO + "/actions/runs/123)", report)
            self.assertIn("повторный запрос не отправлялся", report)
            self.assertIn("android: не подтвержден (ValueError)", report)
            self.assertIn("windows: [windows-ready]", report)

    def test_entrypoint_requires_event_and_valid_gate_mode_before_preparing(self):
        for event, mode in (("push", ""), ("push", "other"), ("pull_request", "automatic"),
                            ("workflow_dispatch", "automatic")):
            env = {"GITHUB_SHA": SHA, "GITHUB_REF": "refs/heads/main", "GITHUB_REPOSITORY": r.REPO,
                   "GITHUB_EVENT_NAME": event, "SONAR_CANDIDATE_PUSH_MODE": mode}
            with patch.dict(r.os.environ, env), patch.object(r, "command", return_value=SHA), \
                    patch.object(r, "prepare") as prep:
                with self.assertRaisesRegex(ValueError, "подтвержденный push"):
                    r.main()
                prep.assert_not_called()

    def test_empty_trust_stops_before_any_dispatch(self):
        with patch.dict(r.os.environ, {"GITHUB_SHA": SHA, "GITHUB_REF": "refs/heads/main", "GITHUB_REPOSITORY": r.REPO,
                                       "GITHUB_EVENT_NAME": "workflow_dispatch", "SONAR_CANDIDATE_PUSH_MODE": ""}), \
                patch.object(r,"command",return_value=SHA), patch.object(r.update_keys,"artifact_keys",return_value={}), \
                patch.object(r,"prepare") as prep:
            with self.assertRaisesRegex(ValueError, "уровне репозитория или организации"):
                r.main()
            prep.assert_not_called()


class Packages(unittest.TestCase):
    def fixture(self, p):
        priv=Ed25519PrivateKey.generate()
        pub=priv.public_key()
        keys={r.update_signing.key_id(pub):pub}
        tag=f"{p}-build-32" if p!="windows" else "windows-v1.2.0+10"
        digest=hashlib.sha256(b"abc").hexdigest()
        fields={"platform":p,"id":tag,"size":3,"sha256":digest,"published_at":1}
        sig=r.update_signing.sign_artifact(fields,priv)
        names=[r.builds.FILES[p],"sonar-artifact.jws"]
        if p=="windows":
            names+=["sonar_1.2.0_x64-setup.exe","sonar_1.2.0_x64-setup.exe.sig"]
        assets=[{"name":n,"size":len(sig) if i==1 else 3,"state":"uploaded","id":i+1,"digest":"sha256:"+digest,
                 "url":f"https://api.github.com/repos/folzy1092/Sonar/releases/assets/{i+1}"} for i,n in enumerate(names)]
        rel={"assets":assets,"tag_name":tag,"name":"Sonar 1.2.0 (32)" if p!="windows" else "Sonar 1.2.0 для Windows (сборка 10)",
             "published_at":"2026-12-20","draft":False,"prerelease":True}
        return keys,tag,sig,rel
    def verify(self,p,keys,tag,sig,rel,sha=SHA):
        def api(path,*,binary=False):
            if path.startswith("releases/tags/"): return rel
            if path.startswith("git/ref/"): return {"object":{"type":"commit","sha":sha}}
            if path=="releases/assets/2" and binary: return sig
            raise AssertionError(path)
        with patch.object(r,"api",side_effect=api):
            return r.verify_candidate(p,tag,SHA,keys)
    def test_accepts_all_three(self):
        for p in r.PLATFORMS:
            parts=self.fixture(p)
            self.assertEqual(self.verify(p,*parts),parts[1])
    def test_rejects_mismatched_sha_signature_digest_draft_and_incomplete_package(self):
        k,tag,sig,rel=self.fixture("windows")
        with self.assertRaises(ValueError): self.verify("windows",k,tag,sig,rel,OTHER)
        with self.assertRaises(ValueError): self.verify("windows",{},tag,sig,rel)
        for key,value in (("draft",True),("prerelease",False)):
            with self.assertRaises(ValueError): self.verify("windows",k,tag,sig,{**rel,key:value})
        for i in range(len(rel["assets"])):
            copied=copy.deepcopy(rel)
            copied["assets"][i]["state"]="starter"
            with self.assertRaises((KeyError,ValueError)): self.verify("windows",k,tag,sig,copied)
        for i in (0,2):
            copied=copy.deepcopy(rel);copied["assets"][i]["digest"]="sha256:"+"0"*64
            with self.assertRaises(ValueError): self.verify("windows",k,tag,sig,copied)

class DispatchedRead(unittest.TestCase):
    """Real prepare → api → gh argument + stdout/stderr contract; subprocess only is stubbed."""

    def replay(self, platform, replies, calls, checks, *, enforced=True, tracked=None, tick=None):
        def cli(args, **kw):
            path = args[-1].removeprefix("repos/" + r.REPO + "/")
            calls.append((path, "--method" in args))
            if "/runs?" in path:
                body = {"total_count": int(tracked is not None), "workflow_runs": [tracked] if tracked else []}
            elif path == "git/ref/heads/main":
                body = {"object": {"sha": SHA}}
            elif path.endswith("/dispatches"):
                body = {"workflow_run_id": 123}
            elif path == "actions/runs/123":
                if tick is not None:
                    tick.append(kw["timeout"])
                reply = replies.pop(0)
                if isinstance(reply, BaseException):
                    raise reply
                status, headers, body = reply
                # gh emits LF between status/headers and CRLF before body; do not infer HTTP from JSON text.
                head = (f"HTTP/2.0 {status} mock\n" + "".join(k + ": " + v + "\n" for k,v in headers.items()) +
                        "\r\n").encode() if "--include" in args else b""
                out = head + json.dumps(body).encode()
                if status >= 400:
                    raise subprocess.CalledProcessError(1, args, output=out, stderr=b"gh: message not classified by its text")
                return subprocess.CompletedProcess(args, 0, stdout=out)
            else:
                raise AssertionError(path)
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps(body).encode())
        def verify(p, tag, sha, keys):
            checks.append((p, tag, sha))
            return tag
        with patch.object(r.subprocess, "run", side_effect=cli), patch.object(r.time, "sleep") as sleep, \
                patch.object(r.time, "monotonic", return_value=0), patch.object(r, "verify_candidate", side_effect=verify):
            return r.prepare(platform, SHA, [], {}, 32, "1.2.0", enforced), sleep.call_args_list

    def test_all_three_survive_transient_exact_get_and_keep_single_access_dispatch(self):
        for p in r.PLATFORMS:
            calls, verified, timeouts = [], [], []
            ok = run(p, display_title=r.candidate_title(SHA, True))
            tag, sleeps = self.replay(p, [(404, {}, {}), (503, {}, {}), (429, {"Retry-After": "9"}, {}),
                                          (200, {}, ok)], calls, verified, tick=timeouts)
            self.assertEqual([u for u, post in calls if post], [f"actions/workflows/{p}.yml/dispatches"])
            self.assertEqual([u for u, post in calls if u.startswith("actions/runs/")], ["actions/runs/123"] * 4)
            self.assertEqual(verified, [(p, tag, SHA)])
            self.assertGreaterEqual(sleeps[-1].args[0], 9)
            self.assertTrue(all(0 < t <= 20 for t in timeouts))

    def test_transient_transport_on_confirmed_id_retries_without_rerun(self):
        p = "ios"
        ok = run(p, display_title=r.candidate_title(SHA, True))
        calls, checks = [], []
        self.replay(p, [subprocess.TimeoutExpired("gh", 8),
                        subprocess.CalledProcessError(1, "gh", stderr=b"error connecting to api.github.com"),
                        (200, {}, ok)], calls, checks, tracked={**ok, "status": "in_progress", "conclusion": None})
        self.assertFalse(any(post for _, post in calls))
        self.assertEqual(len(checks), 1)

    def test_terminal_errors_do_not_retry_or_claim_verified(self):
        for code, headers in ((401, {}), (403, {}), (422, {}), (429, {"Retry-After": "3600"})):
            with self.subTest(code=code):
                calls, checks = [], []
                with self.assertRaises((ValueError, subprocess.SubprocessError)):
                    self.replay("ios", [(code, headers, {"message": "connection reset"})], calls, checks)
                self.assertEqual(checks, [])
                self.assertEqual(calls.count(("actions/runs/123", False)), 1)
                self.assertEqual(sum(post for _, post in calls), 1)

    def test_404_after_confirmation_or_unknown_cli_exit_is_terminal(self):
        for error in ((404, {}, {}), subprocess.CalledProcessError(1, ["gh"], stderr=b"gh auth login required"),
                      subprocess.CalledProcessError(1, ["gh"], stderr=b"error connecting to api.github.com (HTTP 403)")):
            calls, verified = [], []
            known = run("ios", status="in_progress", conclusion=None, display_title=r.candidate_title(SHA, True))
            with self.assertRaises((ValueError, subprocess.SubprocessError)):
                self.replay("ios", [error], calls, verified, tracked=known)
            self.assertEqual(calls.count(("actions/runs/123", False)), 1)
            self.assertFalse(any(post for _, post in calls))
            self.assertFalse(verified)

    def test_unavailable_bounded_without_another_dispatch_or_source_change(self):
        ok = run("ios", display_title=r.candidate_title(SHA, True))
        for replies, error in (([(404, {}, {})] * 5, r.PendingRunMetadataError),
                               ([(503, {}, {}), (200, {}, {**ok, "head_sha": OTHER})], ValueError),
                               ([(503, {}, {}), (200, {}, {**ok, "display_title": r.candidate_title(SHA, False)})], ValueError)):
            with self.subTest(error=error):
                size, calls, checks = len(replies), [], []
                with self.assertRaises(error):
                    self.replay("ios", replies.copy(), calls, checks)
                self.assertEqual(calls.count(("actions/runs/123", False)), size)
                self.assertEqual(sum(post for _, post in calls), 1)
                self.assertEqual(checks, [])


class Workflow(unittest.TestCase):
    def test_macos_owner_gate_and_preview_separation(self):
        w = yaml.load((r.ROOT / ".github/workflows/macos.yml").read_text(), Loader=yaml.BaseLoader)
        self.assertEqual(w["on"]["push"], {"branches": ["main"], "paths": [".github/release-requests/macos.txt"]})
        self.assertEqual(w["on"]["workflow_dispatch"]["inputs"]["expected_sha"]["required"], "true")
        self.assertEqual(w["permissions"], {"contents": "read"})
        owner = ("github.repository == 'folzy1092/Sonar' && github.ref == 'refs/heads/main'"
                 " && github.actor_id == github.repository_owner_id && github.triggering_actor == github.repository_owner")
        gate = w["jobs"]["push-request"]
        self.assertEqual(gate["if"], "${{ github.event_name == 'push' && " + owner +
                         " && github.event.sender.id == fromJSON(github.repository_owner_id) }}")
        self.assertEqual(gate["permissions"], {"contents": "read"})
        self.assertEqual(gate["steps"], [
            {"uses": "actions/checkout@v5", "with": {"ref": "${{ github.sha }}", "fetch-depth": "0", "persist-credentials": "false"}},
            {"id": "gate", "run": "python3 .github/scripts/candidate_push.py --macos"},
        ])
        build = w["jobs"]["universal"]
        self.assertEqual(build["needs"], "push-request")
        self.assertIn("github.event_name == 'pull_request' || github.event_name == 'workflow_dispatch'", build["if"])
        validated = ("needs.push-request.result == 'success' && needs.push-request.outputs.source == github.sha"
                     " && needs.push-request.outputs.mode == 'request'")
        self.assertIn(validated, build["if"])
        for job in (gate, build):
            self.assertNotIn("environment", job)
            self.assertNotIn("secrets.", str(job))
            self.assertNotIn("gh release", str(job))
            self.assertEqual(job["steps"][0]["with"]["ref"], "${{ github.sha }}")
        j = w["jobs"]["candidate"]
        self.assertEqual(j["needs"], ["push-request", "universal"])
        self.assertEqual(j["environment"], "default")
        self.assertEqual(j["permissions"], {"contents": "write"})
        self.assertEqual(j["if"], "${{ !cancelled() && needs.universal.result == 'success' && " +
            owner.replace(" && github.actor_id", " && github.actor == github.repository_owner && github.actor_id") +
            " && ((github.event_name == 'workflow_dispatch' && inputs.expected_sha == github.sha && needs.push-request.result == 'skipped') || "
            "(github.event_name == 'push' && github.event.sender.id == fromJSON(github.repository_owner_id) && " + validated + ")) }}")
        self.assertEqual(j["steps"][0]["with"]["ref"], "${{ github.sha }}")
        publish = j["steps"][-1]["run"]
        self.assertEqual(publish.count('commits/main'), 2)
        self.assertIn('tauri signer sign Sonar.app.tar.gz', publish)
        self.assertIn('sign-artifact.mjs macos', publish)
        self.assertIn('Sonar.app.tar.gz Sonar.app.tar.gz.sig Sonar.dmg sonar-artifact.jws', publish)
        self.assertIn('--target "$GITHUB_SHA" --prerelease --latest=false', publish)
        self.assertNotIn('/api/updates/ci', publish)

    def test_entrypoint_and_owner_gate(self):
        def load(name):
            return yaml.load((r.ROOT/f".github/workflows/{name}.yml").read_text(),Loader=yaml.BaseLoader)
        w=load("release-candidates")
        self.assertEqual(w["on"], {"workflow_dispatch": "",
            "push": {"branches": ["main"], "paths": ["windows/**", "ios/**", "android/**",
                "shared/settings-profile*.ts", "updates/lyrics-rules.json", ".github/release-requests/all.txt"]}})
        self.assertEqual(w["permissions"], {})
        request = w["jobs"]["push-request"]
        self.assertEqual(request["permissions"], {"contents": "read"})
        owner = ("github.repository == 'folzy1092/Sonar' && github.ref == 'refs/heads/main'"
                 " && github.actor_id == github.repository_owner_id && github.triggering_actor == github.repository_owner")
        self.assertEqual(request["if"], "${{ github.event_name == 'push' && " + owner
            + " && github.event.sender.id == fromJSON(github.repository_owner_id) }}")
        self.assertNotIn("environment", request)
        self.assertEqual(request["steps"], [
            {"uses": "actions/checkout@v4", "with": {"ref": "${{ github.sha }}", "fetch-depth": "0", "persist-credentials": "false"}},
            {"id": "gate", "env": {"SONAR_ENFORCE_BUILD_ACCESS": "${{ vars.SONAR_ENFORCE_BUILD_ACCESS }}"},
             "run": "python3 .github/scripts/candidate_push.py"},
        ])
        j = w["jobs"]["candidates"]
        self.assertEqual(j["needs"], "push-request")
        self.assertEqual(j["if"], "${{ !cancelled() && " + owner +
            " && ((github.event_name == 'workflow_dispatch' && needs.push-request.result == 'skipped') || "
            "(github.event_name == 'push' && needs.push-request.result == 'success' "
            "&& needs.push-request.outputs.source == github.sha "
            "&& (needs.push-request.outputs.mode == 'automatic' || needs.push-request.outputs.mode == 'request'))) }}")
        self.assertNotIn("environment",j)
        self.assertEqual(j["permissions"],{"contents":"read","actions":"write"})
        self.assertEqual(j["concurrency"],{"group":"sonar-release-candidates-${{ github.sha }}","cancel-in-progress":"false"})
        self.assertFalse(any("secrets." in str(step) for step in j["steps"]))
        self.assertEqual(j["steps"][0]["with"]["ref"], "${{ github.sha }}")
        self.assertEqual(j["steps"][-1]["env"]["GH_TOKEN"], "${{ github.token }}")
        self.assertEqual(j["steps"][-1]["env"]["SONAR_CANDIDATE_PUSH_MODE"], "${{ needs.push-request.outputs.mode }}")
        self.assertEqual(j["steps"][-1]["env"]["SONAR_UPDATE_CI_PUBLIC_KEYS"], "${{ vars.SONAR_UPDATE_CI_PUBLIC_KEYS }}")
        for p in r.PLATFORMS:
            w=load(p)
            self.assertIn("!inputs.refresh_latest && !inputs.announce && inputs.expected_sha == github.sha",w["run-name"])
            self.assertIn("inputs.require_build_access && ' (access)'", w["run-name"])
            if p!="windows":
                self.assertIn("inputs.publish && 'release' || 'preview'",w["concurrency"]["group"])
                self.assertIn("!(github.event_name == 'workflow_dispatch' && inputs.publish)",w["concurrency"]["cancel-in-progress"])
            inputs=w["on"]["workflow_dispatch"]["inputs"]
            defaults = {"publish":"false","announce":"false","refresh_latest":"false","expected_sha":"","require_build_access":"false"}
            if p == "ios":
                defaults.update(ios_build_runner="macos-15", ios_test_runner="macos-15")
            self.assertEqual({k:v.get("default") for k,v in inputs.items()}, defaults)

    def test_ios_explicit_runner_whitelist_and_unchanged_release_gate(self):
        w = yaml.load((r.ROOT / ".github/workflows/ios.yml").read_text(), Loader=yaml.BaseLoader)
        choices = w["on"]["workflow_dispatch"]["inputs"]
        for key in ("ios_build_runner", "ios_test_runner"):
            self.assertEqual(choices[key]["type"], "choice")
            self.assertEqual(choices[key]["options"], ["macos-15", "macos-15-intel"])
            self.assertEqual(choices[key]["default"], "macos-15")
        build, test = w["jobs"]["build"], w["jobs"]["test"]
        self.assertIn("inputs.ios_build_runner == 'macos-15-intel' && 'macos-15-intel' || 'macos-15'", build["runs-on"])
        self.assertIn("inputs.publish != true && inputs.ios_test_runner == 'macos-15-intel'", test["runs-on"])
        self.assertIn("github.actor == github.repository_owner", build["steps"][0]["env"]["OWNER_REQUEST"])
        self.assertIn("github.actor_id == github.repository_owner_id", build["steps"][0]["env"]["OWNER_REQUEST"])
        self.assertIn("github.triggering_actor == github.repository_owner", build["steps"][0]["env"]["OWNER_REQUEST"])
        for job in (build, test):
            cache = next(s for s in job["steps"] if s.get("uses") == "actions/cache@v4")
            for key in ("key", "restore-keys"):
                for scope in ("runner.arch", "steps.image.outputs.v", "env.XCODE"):
                    self.assertIn(scope, cache["with"][key])
        archive = next(s["run"] for s in build["steps"] if s.get("name") == "Сборка IPA")
        self.assertIn("-destination 'generic/platform=iOS'", archive)
        self.assertIn('test "$(lipo -archs "$binary")" = arm64', archive)
        self.assertIn("vtool -show-build", archive)
        self.assertIn("platform[[:space:]]+IOS", archive)
        self.assertEqual(w["jobs"]["release"]["needs"], ["test", "build"])
        self.assertIn("inputs.expected_sha == github.sha", w["jobs"]["release"]["if"])
        self.assertIn("sign-artifact.mjs ios", str(w["jobs"]["release"]["steps"]))

    def test_ios_runner_shell_guards_fail_closed(self):
        w = yaml.load((r.ROOT / ".github/workflows/ios.yml").read_text(), Loader=yaml.BaseLoader)
        base = {"GITHUB_EVENT_NAME":"workflow_dispatch", "GITHUB_REF":"refs/heads/main", "GITHUB_SHA":SHA,
                "EXPECTED_SHA":SHA, "OWNER_REQUEST":"true", "RUNNER_ARCH":"X64",
                "PUBLISH":"true", "ANNOUNCE":"false", "REFRESH_LATEST":"false",
                "REQUESTED_BUILD_RUNNER":"macos-15-intel", "REQUESTED_TEST_RUNNER":"macos-15-intel"}
        def check(job, overrides, expected):
            script = w["jobs"][job]["steps"][0]["run"]
            env = dict(base, **overrides)
            completed = subprocess.run(["bash", "-e", "-o", "pipefail", "-c", script],
                                       env=env, capture_output=True, text=True)
            self.assertEqual(completed.returncode == 0, expected, (job, overrides, completed.stdout, completed.stderr))
        check("build", {}, True)
        for override in ({"OWNER_REQUEST":"false"}, {"EXPECTED_SHA":OTHER}, {"GITHUB_REF":"refs/heads/dev"},
                         {"ANNOUNCE":"true"}, {"REFRESH_LATEST":"true"}, {"RUNNER_ARCH":"ARM64"},
                         {"GITHUB_EVENT_NAME":"push"}, {"REQUESTED_BUILD_RUNNER":"self-hosted"}):
            check("build", override, False)
        check("build", {"REQUESTED_BUILD_RUNNER":"", "RUNNER_ARCH":"ARM64", "GITHUB_EVENT_NAME":"push"}, True)
        check("build", {"PUBLISH":"false", "OWNER_REQUEST":"false"}, True)
        check("test", {"PUBLISH":"false"}, True)
        check("test", {}, False)
        check("test", {"PUBLISH":"false", "RUNNER_ARCH":"ARM64"}, False)
        check("test", {"PUBLISH":"false", "REQUESTED_TEST_RUNNER":"unknown"}, False)
        check("test", {"REQUESTED_TEST_RUNNER":"", "RUNNER_ARCH":"ARM64", "GITHUB_EVENT_NAME":"push"}, True)


if __name__ == "__main__":
    unittest.main()
