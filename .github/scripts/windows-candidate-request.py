"""Recognize trusted Windows candidate pushes using real Git objects."""
import json
import os
import re
import subprocess
from pathlib import Path

REQUEST = b".github/release-requests/windows.txt"
SHA = re.compile(r"[0-9a-f]{40}")
SHARED_INPUT = re.compile(rb"shared/settings-profile[^/]*\.ts")


def git(*args):
    return subprocess.check_output(["git", *args])


def push_base(event, head):
    before = event.get("before")
    if (event.get("ref") != "refs/heads/main"
            or any(event.get(flag) is not False for flag in ("created", "deleted", "forced"))
            or not isinstance(before, str) or not SHA.fullmatch(before)
            or not SHA.fullmatch(head) or event.get("after") != head
            or git("rev-parse", "HEAD").strip() != head.encode()):
        return None

    # Limit candidates to a real, non-empty fast-forward from the previous main tip.
    if before == head or subprocess.run(["git", "merge-base", "--is-ancestor", before, head],
                                        capture_output=True, check=False).returncode:
        return None
    return before


def exact_request(before, head):
    parents = git("cat-file", "commit", head).split(b"\n\n", 1)[0].splitlines()
    if [line for line in parents if line.startswith(b"parent ")] != [b"parent " + before.encode()]:
        return False
    path = REQUEST.decode()
    if not git("ls-tree", "-z", head, "--", path).startswith(b"100644 blob "):
        return False
    return git("show", f"{head}:{path}") == before.encode() + b"\n"


def candidate(event, head, auto_enabled=False):
    before = push_base(event, head)
    if before is None:
        return None
    # Compare Git objects, not a possibly truncated list from the push payload.
    changed = git("diff", "--name-only", "--no-renames", "-z", before, head).split(b"\0")[:-1]
    if changed == [REQUEST] and exact_request(before, head):
        return "request", before
    if (auto_enabled and not any(p.startswith(b".github/") for p in changed)
            and any(p.startswith(b"windows/") or SHARED_INPUT.fullmatch(p) for p in changed)):
        return "automatic", head
    return None


def approved(event, head):
    # The explicit marker contract is also exercised without enabling automatic mode.
    return candidate(event, head) is not None


if __name__ == "__main__":
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    decision = candidate(event, os.environ["GITHUB_SHA"], os.environ.get("AUTO_CANDIDATE") == "1")
    if decision is not None:
        route, source = decision
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"approved=true\nsource={source}\nroute={route}\n")
