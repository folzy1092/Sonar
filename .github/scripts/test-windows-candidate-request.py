"""Git fixtures for the trusted explicit Windows candidate path."""
import os
import runpy
import subprocess
import tempfile
import unittest
from pathlib import Path

POLICY = runpy.run_path(str(Path(__file__).with_name("windows-candidate-request.py")))
approved = POLICY["approved"]
candidate = POLICY["candidate"]
REQUEST = Path(POLICY["REQUEST"].decode())


class RequestTests(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        old = Path.cwd()
        os.chdir(scratch.name)
        self.addCleanup(os.chdir, old)
        self.git("init", "--quiet")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        Path("source").write_text("original")
        self.before = self.commit()

    @staticmethod
    def git(*args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def commit(self):
        self.git("add", ".")
        self.git("commit", "--quiet", "-m", "fixture")
        return self.git("rev-parse", "HEAD")

    def marker(self, data=None):
        REQUEST.parent.mkdir(parents=True, exist_ok=True)
        REQUEST.write_bytes(data if data is not None else (self.before + "\n").encode())

    def event(self, head, **overrides):
        return {"ref": "refs/heads/main", "before": self.before, "after": head,
                "created": False, "deleted": False, "forced": False, **overrides}

    def test_exact_parent_request(self):
        self.marker()
        head = self.commit()
        self.assertTrue(approved(self.event(head), head))
        for overrides in ({"ref": "refs/heads/dev"}, {"forced": True}, {"created": True},
                          {"deleted": True}, {"after": self.before}, {"before": "0" * 40}):
            self.assertFalse(approved(self.event(head, **overrides), head))

    def test_other_file_same_commit(self):
        self.marker()
        Path("source").write_text("changed")
        head = self.commit()
        self.assertFalse(approved(self.event(head), head))

    def test_invalid_marker(self):
        self.marker((self.before + "\r\n").encode())
        head = self.commit()
        self.assertFalse(approved(self.event(head), head))

    def test_stale_marker_on_later_code_push(self):
        self.marker()
        self.before = self.commit()
        Path("source").write_text("changed")
        head = self.commit()
        self.assertFalse(approved(self.event(head), head))

    def test_extra_commit_in_push(self):
        Path("source").write_text("changed")
        intervening = self.commit()
        self.marker((intervening + "\n").encode())
        head = self.commit()
        self.assertFalse(approved(self.event(head), head))

    def test_symlink_not_accepted(self):
        REQUEST.parent.mkdir(parents=True)
        REQUEST.symlink_to(self.before + "\n")
        head = self.commit()
        self.assertFalse(approved(self.event(head), head))


    def changed_file(self, name):
        path = Path(name)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("changed")
        return self.commit()

    def test_ordinary_push_is_left_to_the_all_platform_coordinator(self):
        for path in ("windows/src/my-fix.ts", "shared/settings-profile-codec.ts",
                     ".github/release-requests/all.txt"):
            with self.subTest(path=path):
                head = self.changed_file(path)
                self.assertIsNone(candidate(self.event(head), head))
                self.git("reset", "--hard", self.before)

    def test_explicit_request_still_uses_parent(self):
        self.marker()
        head = self.commit()
        self.assertEqual(candidate(self.event(head), head), ("request", self.before))

    def test_non_fast_forward_does_not_stage_even_with_marker(self):
        sibling = self.changed_file("other")
        self.git("checkout", "--detach", "--quiet", self.before)
        self.marker()
        head = self.commit()
        self.assertIsNone(candidate(self.event(head, before=sibling), head))


if __name__ == "__main__":
    unittest.main()
