"""Офлайн-контракт точки входа, повторов и пакетов обычных входящих."""
import copy
import hashlib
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
            "run_number": 10, "run_attempt": 1, "status": "completed", "conclusion": "success", **override}


def result(platform, known=(), posts=None, state=None, current=SHA):
    calls = []
    state = state or [run(platform)]
    def api(path, data=None):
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
    with patch.object(r, "api", side_effect=api), patch.object(r.time, "sleep"), \
            patch.object(r, "verify_candidate", side_effect=lambda p,t,s,k:t):
        try:
            return r.prepare(platform, SHA, [], {}, 32, "1.2.0")
        finally:
            if posts is not None:
                posts.extend((p,d) for p,d in calls if d is not None)


class Routing(unittest.TestCase):
    def test_all_platforms_use_safe_payload_and_own_number(self):
        for p in r.PLATFORMS:
            calls = []
            self.assertEqual(result(p, posts=calls), "windows-v1.2.0+10" if p=="windows" else f"{p}-build-32")
            self.assertEqual(calls, [(f"actions/workflows/{p}.yml/dispatches", {"ref":"main",
                "return_run_details": True, "inputs": {"expected_sha":SHA,"publish":"true","announce":"false","refresh_latest":"false"}})])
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
    def test_unrelated_or_ambiguous_runs(self):
        for field in ("path","head_branch","head_sha","event","display_title"):
            self.assertFalse(r.identity("ios",SHA,run("ios",**{field:"other"})))
        with self.assertRaises(ValueError):
            result("android", [run("android"),run("android")])
    def test_existing_exact_tag_no_write(self):
        with patch.object(r,"api",side_effect=AssertionError), patch.object(r,"verify_candidate",return_value="matched") as verify:
            self.assertEqual(r.prepare("ios",SHA,["ios-latest","android-build-32","ios-build-32"],{},32,"1.2.0"),"matched")
            verify.assert_called_once_with("ios","ios-build-32",SHA,{})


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
            def prepare(platform, sha, tags, keys, build, version):
                with lock:
                    seen.append((platform, sha, build))
                barrier.wait(timeout=3)
                if platform == broken:
                    raise RuntimeError("сборка не завершена")
                return platform + "-ready"
            with TemporaryDirectory() as tmp:
                summary = Path(tmp)/"summary"
                env = {"GITHUB_SHA":SHA, "GITHUB_REPOSITORY":r.REPO, "GITHUB_REF":"refs/heads/main",
                       "GITHUB_STEP_SUMMARY":str(summary)}
                with patch.dict(r.os.environ,env), patch.object(r,"command",side_effect=[SHA,"","32"]), \
                        patch.object(r.update_keys,"artifact_keys",return_value={"test":1}), \
                        patch.object(r,"prepare",side_effect=prepare):
                    self.assertEqual(r.main(), int(broken is not None))
                self.assertEqual(set(seen),{(p,SHA,32) for p in r.PLATFORMS})
                self.assertEqual("не подтвержден" in summary.read_text(), broken is not None)
    def test_empty_trust_stops_before_any_dispatch(self):
        with patch.dict(r.os.environ,{"GITHUB_SHA":SHA,"GITHUB_REF":"refs/heads/main","GITHUB_REPOSITORY":r.REPO}), \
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


class Workflow(unittest.TestCase):
    def test_entrypoint_and_owner_gate(self):
        def load(name):
            return yaml.load((r.ROOT/f".github/workflows/{name}.yml").read_text(),Loader=yaml.BaseLoader)
        w=load("release-candidates")
        self.assertEqual(set(w["on"]),{"workflow_dispatch"})
        self.assertEqual(w["permissions"],{})
        j=w["jobs"]["candidates"]
        self.assertEqual(j["if"],"github.repository == 'folzy1092/Sonar' && github.ref == 'refs/heads/main' && github.actor_id == github.repository_owner_id && github.triggering_actor == github.repository_owner")
        self.assertNotIn("environment",j)
        self.assertEqual(j["permissions"],{"contents":"read","actions":"write"})
        self.assertEqual(j["concurrency"],{"group":"sonar-release-candidates-${{ github.sha }}","cancel-in-progress":"false"})
        self.assertFalse(any("secrets." in str(step) for step in j["steps"]))
        self.assertEqual(j["steps"][-1]["env"]["SONAR_UPDATE_CI_PUBLIC_KEYS"], "${{ vars.SONAR_UPDATE_CI_PUBLIC_KEYS }}")
        for p in r.PLATFORMS:
            w=load(p)
            self.assertIn("!inputs.refresh_latest && !inputs.announce && inputs.expected_sha == github.sha",w["run-name"])
            if p!="windows":
                self.assertIn("inputs.publish && 'release' || 'preview'",w["concurrency"]["group"])
                self.assertIn("!(github.event_name == 'workflow_dispatch' && inputs.publish)",w["concurrency"]["cancel-in-progress"])
            inputs=w["on"]["workflow_dispatch"]["inputs"]
            self.assertEqual({k:v.get("default") for k,v in inputs.items()},
                             {"publish":"false","announce":"false","refresh_latest":"false","expected_sha":""})


if __name__ == "__main__":
    unittest.main()
