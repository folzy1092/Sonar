"""Git fixtures for the explicit Windows candidate path."""
import os
import runpy
import subprocess
import tempfile
import unittest
from pathlib import Path

POLICY = runpy.run_path(str(Path(__file__).with_name("windows-candidate-request.py")))
approved = POLICY["approved"]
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


if __name__ == "__main__":
    unittest.main()
