"""Recognize an explicit release request, never interpret it as code or configuration."""
import json
import os
import re
import subprocess
from pathlib import Path

REQUEST = b".github/release-requests/windows.txt"
SHA = re.compile(r"[0-9a-f]{40}")


def git(*args):
    return subprocess.check_output(["git", *args])


def approved(event, head):
    before = event.get("before")
    if (event.get("ref") != "refs/heads/main"
            or any(event.get(flag) is not False for flag in ("created", "deleted", "forced"))
            or not isinstance(before, str) or not SHA.fullmatch(before)
            or not SHA.fullmatch(head) or event.get("after") != head
            or git("rev-parse", "HEAD").strip() != head.encode()):
        return False

    # Compare real Git objects, not a possibly truncated list from the push payload.
    # Require exactly one parent and exactly one changed path.
    parents = git("cat-file", "commit", head).split(b"\n\n", 1)[0].splitlines()
    if [line for line in parents if line.startswith(b"parent ")] != [b"parent " + before.encode()]:
        return False
    if git("diff-tree", "-r", "--no-commit-id", "--name-only", "--no-renames", "-z",
           before, head) != REQUEST + b"\0":
        return False
    path = REQUEST.decode()
    if not git("ls-tree", "-z", head, "--", path).startswith(b"100644 blob "):
        return False
    return git("show", f"{head}:{path}") == before.encode() + b"\n"


if __name__ == "__main__":
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    if approved(event, os.environ["GITHUB_SHA"]):
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"approved=true\nsource={event['before']}\n")
