"""Read-only check of the Sonar preview/release split. Requires PyYAML.

Checks the known workflows and representative event/ref/path cases. It does not evaluate arbitrary
Actions expressions, verify repository/environment settings, or run GitHub Actions.
"""
from __future__ import annotations

import copy
from fnmatch import fnmatchcase
from itertools import product
from pathlib import Path
import re
import sys

import yaml


MAIN = "refs/heads/main"
DEV = "refs/heads/dev"
WORK = "refs/heads/sonar-goal-ci-permissions"
TAG = "refs/tags/preview-fixture"
PULL = "refs/pull/42/merge"
MAIN_ONLY = "github.ref == 'refs/heads/main'"
PREVIEW_ONLY = "github.ref != 'refs/heads/main'"
SITE_GROUP = "${{ github.ref == 'refs/heads/main' && 'site' || format('site-{0}', github.ref) }}"
ANDROID_RELEASE = f"github.event_name == 'push' && {MAIN_ONLY}"
READ = {"contents": "read"}
WRITE = {"contents": "write"}

PUSH_PATHS = {
    "ios": ("ios/**", ".github/workflows/ios.yml"),
    "android": ("android/**", "windows/src/i18n/**", ".github/workflows/android.yml"),
    "windows": ("windows/**", "shared/settings-profile*.ts", ".github/workflows/windows.yml"),
    "site": ("site/**", "shared/settings-profile*.ts", "updates/**", "brand/**", "windows/src/lib/subscription.ts",
             "windows/src/lib/share-link.ts", ".github/workflows/site.yml"),
    "server": ("server/**", ".github/workflows/server.yml"),
}
PR_PATHS = {"android": PUSH_PATHS["android"], "server": ("server/**",)}
PREVIEWS = {"ios": ("test", "build"), "android": ("scripts", "build"),
            "windows": ("preview",), "site": ("preview",), "server": ("test",)}
WRITERS = {"ios": "release", "android": "release", "windows": "build", "site": "build"}
SAMPLES = {"ios": "ios/Sonar/App.swift", "android": "android/app/build.gradle.kts",
           "windows": "windows/src/index.ts", "site": "site/src/index.astro", "server": "server/sonar/web.py"}
PUBLISH = re.compile(r"\bgh\s+release\s+(create|upload|edit|delete)\b|/api/updates/ci\b|deploy-pages")
SECRET = re.compile(r"\bsecrets\s*[.\[]|\bsecrets\s*:")


class GateError(ValueError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise GateError(message)


def load(root: Path) -> dict[str, dict]:
    return {
        label: yaml.load((root / ".github" / "workflows" / f"{label}.yml").read_text(encoding="utf-8"),
                         Loader=yaml.BaseLoader)
        for label in PUSH_PATHS
    }


def _checks_only(label: str, workflow: dict, job: dict) -> None:
    require(job.get("permissions", workflow["permissions"]) == READ, f"{label}: no write/OIDC permissions")
    require("environment" not in job and "secrets" not in job and "uses" not in job,
            f"{label}: no release environment, passed secrets or reusable wrapper")
    body = yaml.dump(job)
    require(not SECRET.search(body) and not PUBLISH.search(body), f"{label}: no secret or publish step")
    checkout = [step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@")]
    require(bool(checkout) and all(step.get("with", {}).get("persist-credentials") == "false" for step in checkout),
            f"{label}: checkout credentials must not persist")


def _windows(workflow: dict) -> None:
    jobs = workflow["jobs"]
    main_steps = jobs["build"]["steps"]
    preview_steps = jobs["preview"]["steps"]
    stop = next(i for i, step in enumerate(main_steps) if step.get("id") == "ver")
    main_ver = main_steps[stop]
    preview_ver = next(step for step in preview_steps if step.get("id") == "ver")
    # Keep every setup and test step the same in both variants, except for credential persistence.
    preview_prefix = copy.deepcopy(preview_steps[:preview_steps.index(preview_ver)])
    preview_prefix[0]["with"].pop("persist-credentials")
    require(main_steps[:stop] == preview_prefix, "Windows preview must run the same checks/tests as main")
    deny = re.search(r'if \[ "\$\{\{ github\.ref \}\}" != "([^"]+)" \]; then\s+'
                     r'echo "release=false" >> "\$GITHUB_OUTPUT"\s+elif gh release view .*?; then\s+'
                     r'(?:[^\n]+\n)+?else\s+echo "release=true"', main_ver["run"])
    require(deny is not None and deny[1] == MAIN, "Windows release calculation must deny other refs")
    unsigned = [s for s in preview_steps if "npx tauri build" in s.get("run", "")]
    require(len(unsigned) == 1 and '"createUpdaterArtifacts":false' in unsigned[0]["run"],
            "Windows preview must build an unsigned installer")
    require(not SECRET.search(yaml.dump(jobs["build"].get("env", {}))), "Windows signing secrets must be step-scoped")
    signed = [s for s in main_steps if "npx tauri build" in s.get("run", "")]
    require(len(signed) == 1 and '"createUpdaterArtifacts":true' in signed[0]["run"]
            and "secrets.TAURI_SIGNING_PRIVATE_KEY" in signed[0].get("env", {}).get("TAURI_SIGNING_PRIVATE_KEY", ""),
            "Windows main signed build must remain available")
    publish = [s for s in main_steps if PUBLISH.search(s.get("run", ""))]
    require(len(publish) == 2 and all("steps.ver.outputs.release == 'true'" in s.get("if", "") for s in publish),
            "Windows GitHub release and server announcement must retain the release output gate")


def _triggers(workflow: dict, event: str, ref: str, path: str) -> bool:
    settings = workflow["on"]
    if event not in settings:
        return False
    if event == "workflow_dispatch":
        return True
    event_settings = settings[event]
    if event == "push" and "branches" in event_settings:
        if not ref.startswith("refs/heads/") or ref.removeprefix("refs/heads/") not in event_settings["branches"]:
            return False
    return any(fnmatchcase(path, pattern) for pattern in event_settings["paths"])


def _eligible(job: dict, event: str, ref: str) -> bool:
    condition = job.get("if")
    if condition is None:
        return True
    if condition == MAIN_ONLY:
        return ref == MAIN
    if condition == PREVIEW_ONLY:
        return ref != MAIN
    if condition == ANDROID_RELEASE:
        return event == "push" and ref == MAIN
    raise GateError(f"unrecognized job guard: {condition}")


def check(workflows: dict[str, dict]) -> int:
    for label, workflow in workflows.items():
        events = {"push"}
        if label != "server":
            events.add("workflow_dispatch")
        if label in PR_PATHS:
            events.add("pull_request")
        require(set(workflow["on"]) == events, f"{label}: trigger event set changed")
        push = workflow["on"]["push"]
        expected_push = ({"paths": list(PUSH_PATHS[label])} if label == "server"
                         else {"branches": ["main", "dev"], "paths": list(PUSH_PATHS[label])})
        require(push == expected_push, f"{label}: push branches/paths changed")
        if label in PR_PATHS:
            require(workflow["on"]["pull_request"] == {"paths": list(PR_PATHS[label])},
                    f"{label}: pull-request paths changed")
        if label == "ios":
            manual = workflow["on"]["workflow_dispatch"]
            require(set(manual.get("inputs", {})) == {"announce"}
                    and manual["inputs"]["announce"].get("type") == "boolean"
                    and manual["inputs"]["announce"].get("default") == "false",
                    "iOS manual server announcement must remain opt-in")

        require(workflow.get("permissions") == READ and "env" not in workflow,
                f"{label}: workflow defaults must not provide write permissions or shared environment")
        jobs = workflow["jobs"]
        writer = WRITERS.get(label)
        previews = PREVIEWS[label]
        require(set(jobs) == set(previews) | ({writer} if writer else set()), f"{label}: unexpected job")
        for job_name in previews:
            job = jobs[job_name]
            need = PREVIEW_ONLY if label in ("windows", "site") else None
            require(job.get("if") == need, f"{label}/{job_name}: preview job guard changed")
            _checks_only(f"{label}/{job_name}", workflow, job)
        if writer:
            job = jobs[writer]
            need = ANDROID_RELEASE if label == "android" else MAIN_ONLY
            require(job.get("if") == need and job.get("permissions") == WRITE, f"{label}: main writer guard/permission")
            require(any(PUBLISH.search(s.get("run", "")) for s in job["steps"]), f"{label}: old main publish path absent")
            require(job.get("environment") == (None if label == "site" else "default"),
                    f"{label}: main release environment changed")

    _windows(workflows["windows"])
    require(workflows["site"].get("concurrency") == {"group": SITE_GROUP, "cancel-in-progress": "false"},
            "Site preview must not share the main publication queue")
    site = workflows["site"]["jobs"]
    main_site = next(i for i, step in enumerate(site["build"]["steps"]) if PUBLISH.search(step.get("run", "")))
    preview_site = copy.deepcopy(site["preview"]["steps"])
    preview_site[0].pop("with")
    require(site["build"]["steps"][:main_site] == preview_site, "Site preview tests/build must match main")
    ios = workflows["ios"]["jobs"]["release"]["steps"]
    ios_post = next(step for step in ios if "/api/updates/ci" in step.get("run", ""))
    require(ios_post["if"] == f"{MAIN_ONLY} && (github.event_name == 'push' || inputs.announce)",
            "iOS main server announcement conditions changed")

    checked = 0
    for label, workflow in workflows.items():
        for event, ref, path in product(("push", "pull_request", "workflow_dispatch"), (MAIN, DEV, WORK, TAG, PULL),
                                        (SAMPLES[label], f".github/workflows/{label}.yml", "docs/UNRELATED.md")):
            started = _triggers(workflow, event, ref, path)
            eligible = {name for name, job in workflow["jobs"].items() if started and _eligible(job, event, ref)}
            expected_writer = started and label in WRITERS and ref == MAIN and (
                event == "push" or (event == "workflow_dispatch" and label != "android")
            )
            require((WRITERS.get(label) in eligible) == expected_writer, f"unexpected main/preview matrix entry: {label}/{event}/{ref}/{path}")
            if started and (label not in ("windows", "site") or ref != MAIN):
                require(set(PREVIEWS[label]) <= eligible, f"missing preview checks: {label}/{event}/{ref}/{path}")
            checked += 1
    return checked


if __name__ == "__main__":
    if len(sys.argv) != 1:
        raise SystemExit("Usage: python .github/scripts/check-dev-release-gates.py")
    root = Path(__file__).resolve().parents[2]
    try:
        cases = check(load(root))
    except GateError as error:
        raise SystemExit(str(error)) from error
    print(f"Preview permissions and release guards OK ({cases} event/ref/path cases).")
