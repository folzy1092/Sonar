"""Read-only admission for the normal owner push, before obtaining Actions write."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess

REPO = "folzy1092/Sonar"
OWNER = "folzy1092"
OWNER_ID = 87141318
MAIN = "refs/heads/main"
SHA = re.compile(r"[0-9a-f]{40}")
REQUEST = ".github/release-requests/all.txt"
MAC_REQUEST = ".github/release-requests/macos.txt"
CLIENT_ROOTS = (b"ios/", b"android/", b"windows/")
SHARED_PROFILE = re.compile(rb"shared/settings-profile[^/]*\.ts")
BUNDLED_LYRICS = b"updates/lyrics-rules.json"


def git(*args):
    return subprocess.check_output(["git", *args])


def is_application_path(path):
    if path == BUNDLED_LYRICS or SHARED_PROFILE.fullmatch(path):
        return True
    folder, _, relative = path.partition(b"/")
    return (folder + b"/" in CLIENT_ROOTS and bool(relative)
            and not relative.lower().endswith((b".md", b".rst"))
            and not relative.startswith(b"docs/"))


def route_for_push(event, context, *, macos=False):
    """Return mode and checked-out after-SHA, never substitute the marker base."""
    if not isinstance(event, dict):
        return None
    repo = event.get("repository")
    sender = event.get("sender")
    sha = context.get("GITHUB_SHA")
    before = event.get("before")
    if (context.get("GITHUB_EVENT_NAME") != "push" or context.get("GITHUB_REPOSITORY") != REPO
            or context.get("GITHUB_REF") != MAIN or context.get("GITHUB_ACTOR_ID") != str(OWNER_ID)
            or context.get("GITHUB_TRIGGERING_ACTOR") != OWNER
            or not isinstance(repo, dict) or repo.get("full_name") != REPO
            or not isinstance(repo.get("owner"), dict) or repo["owner"].get("id") != OWNER_ID
            or not isinstance(sender, dict) or sender.get("id") != OWNER_ID
            or event.get("ref") != MAIN or event.get("after") != sha
            or any(event.get(flag) is not False for flag in ("created", "deleted", "forced"))
            or not isinstance(sha, str) or not SHA.fullmatch(sha)
            or not isinstance(before, str) or not SHA.fullmatch(before)
            or before in ("0" * 40, sha) or git("rev-parse", "HEAD").strip() != sha.encode()):
        return None

    # Compare Git objects, not the webhook's potentially incomplete changed-file list.
    if subprocess.run(["git", "merge-base", "--is-ancestor", before, sha],
                      capture_output=True, check=False).returncode:
        return None
    paths = git("diff", "--name-only", "--no-renames", "-z", before, sha).split(b"\0")[:-1]
    request = MAC_REQUEST if macos else REQUEST
    if paths == [request.encode()]:
        if (git("rev-list", "--parents", "-n", "1", sha).split() == [sha.encode(), before.encode()]
                and git("ls-tree", "-z", sha, "--", request).startswith(b"100644 blob ")
                and git("cat-file", "-s", f"{sha}:{request}").strip() == b"41"
                and git("show", f"{sha}:{request}") == before.encode() + b"\n"):
            return "request", sha
        return None
    if not macos and not any(path.startswith(b".github/") for path in paths) and any(map(is_application_path, paths)):
        return "automatic", sha
    return None


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--macos", action="store_true", help="Only explicit macOS candidate requests")
    args = parser.parse_args()
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    route = route_for_push(event, os.environ, macos=args.macos)
    if route is not None:
        mode, source = route
        if mode == "automatic" and os.environ.get("SONAR_ENFORCE_BUILD_ACCESS") != "1":
            message = ("Обычный push не запустил сборки. Для автоматических кандидатов нужна переменная "
                       "Actions SONAR_ENFORCE_BUILD_ACCESS=1 на уровне репозитория или организации. "
                       "Для разового явного запроса используйте all.txt. Кандидаты, каналы, ссылки и рассылка не менялись.")
            print(f"::warning::{message}")
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
                print(message, file=summary)
        else:
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write(f"source={source}\nmode={mode}\n")
