"""Read-only inventory of Sonar CI archives; never used to place files on release channels."""
from __future__ import annotations

import asyncio
import re
from collections.abc import Awaitable, Callable
from dataclasses import dataclass

from .builds import API, REPO, BuildError

_RUNS_PER_PAGE = 6
_ARCHIVES = {
    "ios": re.compile(r"Sonar-ios-[1-9][0-9]{0,8}"),
    "android": re.compile(r"sonar-android-debug-[1-9][0-9]{0,8}"),
    "windows": re.compile(r"sonar-windows-[0-9]+\.[0-9]+\.[0-9]+-b[1-9][0-9]{0,8}"),
}
GetJSON = Callable[[str], Awaitable[object]]


@dataclass(frozen=True)
class Archive:
    name: str
    run: int
    artifact: int
    branch: str
    sha: str

    @property
    def url(self) -> str:
        # Never pass an API-supplied URL, credentials, or the temporary storage redirect to Telegram.
        return f"https://github.com/{REPO}/actions/runs/{self.run}/artifacts/{self.artifact}"


def _positive_id(value: object) -> bool:
    return type(value) is int and value > 0


def _eligible_run(run: dict, workflow: str) -> bool:
    repo, head_repo = run.get("repository"), run.get("head_repository")
    path, sha = run.get("path"), run.get("head_sha")
    return (run.get("status") == "completed" and run.get("conclusion") == "success"
            and run.get("event") in ("push", "workflow_dispatch")
            and run.get("head_branch") in ("main", "dev")
            and _positive_id(run.get("id"))
            and isinstance(sha, str) and re.fullmatch(r"[a-f0-9]{40}", sha) is not None
            and isinstance(path, str) and path.partition("@")[0] == f".github/workflows/{workflow}"
            and isinstance(repo, dict) and isinstance(head_repo, dict)
            and repo.get("full_name") == head_repo.get("full_name") == REPO
            and _positive_id(repo.get("id")) and repo["id"] == head_repo.get("id"))


def _archive(run: dict, artifact: dict, pattern: re.Pattern) -> Archive | None:
    name, ident, ref = artifact.get("name"), artifact.get("id"), artifact.get("workflow_run")
    if (artifact.get("expired") is not False or not _positive_id(artifact.get("size_in_bytes"))
            or not isinstance(name, str) or not pattern.fullmatch(name) or not _positive_id(ident)
            or not isinstance(ref, dict)):
        return None
    if (ref.get("id"), ref.get("head_sha"), ref.get("head_branch"), ref.get("repository_id"),
            ref.get("head_repository_id")) != (run["id"], run["head_sha"], run["head_branch"],
                                              run["repository"]["id"], run["head_repository"]["id"]):
        return None
    return Archive(name, run["id"], ident, run["head_branch"], run["head_sha"])


async def page(get_json: GetJSON, platform: str, index: int) -> tuple[list[Archive], bool, bool]:
    """One bounded page; return archives, has-next, partial-error. No binary requests or writes."""
    pattern = _ARCHIVES[platform]
    workflow = f"{platform}.yml"
    data = await get_json(f"{API}/actions/workflows/{workflow}/runs?status=success&per_page={_RUNS_PER_PAGE}&page={index}")
    if not isinstance(data, dict) or not isinstance(data.get("workflow_runs"), list):
        raise BuildError("github")
    rows = data["workflow_runs"]

    async def find(run: dict) -> tuple[Archive | None, bool]:
        try:
            async with asyncio.timeout(5):
                data = await get_json(f"{API}/actions/runs/{run['id']}/artifacts?per_page=30")
        except (BuildError, TimeoutError):
            return None, True
        if not isinstance(data, dict) or not isinstance(data.get("artifacts"), list):
            return None, True
        matches = [a for item in data["artifacts"][:30]
                   if isinstance(item, dict) and (a := _archive(run, item, pattern))]
        # The workflow publishes a single installable archive. Don't guess if there are two.
        return (matches[0], False) if len(matches) == 1 else (None, len(matches) > 1)

    runs = {run["id"]: run for run in rows[:_RUNS_PER_PAGE]
            if isinstance(run, dict) and _eligible_run(run, workflow)}
    result = await asyncio.gather(*(find(run) for run in runs.values()))
    return ([a for a, _ in result if a], len(rows) >= _RUNS_PER_PAGE, any(err for _, err in result))
