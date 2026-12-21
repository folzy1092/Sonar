"""Read-only check of the Sonar preview/release split. Requires PyYAML.

Checks the known workflows and representative event/ref/path/input cases. It does not evaluate
arbitrary Actions expressions, verify repository/environment settings, or run GitHub Actions.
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
CLIENTS = ("ios", "android", "windows")
MANUAL_PUBLISH = f"github.event_name == 'workflow_dispatch' && {MAIN_ONLY} && inputs.publish == true"
CLIENT_RELEASE = "${{ " + MANUAL_PUBLISH + " }}"
MOBILE_RELEASE = CLIENT_RELEASE.replace("inputs.publish == true", "inputs.publish == true && (inputs.expected_sha == '' || inputs.expected_sha == github.sha)")
MOBILE_READY = "steps.candidate.outputs.ready == 'true' && "
MOBILE_HAS_KEY = {"ios": "", "android": "env.HAS_KEY == 'true' && "}
WINDOWS_REQUEST = "${{ github.event_name == 'push' && github.ref == 'refs/heads/main' && github.repository == 'folzy1092/Sonar' && github.actor_id == github.repository_owner_id && github.event.sender.id == fromJSON(github.repository_owner_id) }}"
WINDOWS_REQUEST_SCRIPT = """set -euo pipefail
# Run the gate only against a fast-forward with unchanged action and gate code.
[[ "$EVENT_BEFORE" =~ ^[a-f0-9]{40}$ && "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]] || exit 0
git merge-base --is-ancestor "$EVENT_BEFORE" HEAD || exit 0
git diff --quiet "$EVENT_BEFORE" HEAD -- .github/workflows/windows.yml .github/scripts/windows-candidate-request.py || exit 0
python3 .github/scripts/windows-candidate-request.py
"""
WINDOWS_SIGN = "${{ !cancelled() && github.ref == 'refs/heads/main' && ((github.event_name == 'workflow_dispatch' && needs.request.result == 'skipped' && inputs.publish == true) || (github.event_name == 'push' && needs.request.result == 'success' && needs.request.outputs.approved == 'true' && needs.request.outputs.source != '' && (needs.request.outputs.route == 'request' || needs.request.outputs.route == 'automatic'))) }}"
WINDOWS_PREVIEW = "${{ !cancelled() && (needs.request.result == 'success' || needs.request.result == 'skipped') && needs.request.outputs.approved != 'true' && !(" + MANUAL_PUBLISH + ") }}"
DISPATCH_ONLY = "github.event_name == 'workflow_dispatch' && "
ALLOW_ANNOUNCE = "inputs.announce == true"
WINDOWS_REFRESH = DISPATCH_ONLY + "steps.ver.outputs.release == 'true' && inputs.refresh_latest == true"
MOBILE_REFRESH = {
    label: key + MOBILE_READY + "inputs.refresh_latest == true" for label, key in MOBILE_HAS_KEY.items()
}
ANNOUNCE_GUARDS = {
    "ios": MOBILE_READY + ALLOW_ANNOUNCE,
    "android": MOBILE_HAS_KEY["android"] + MOBILE_READY + ALLOW_ANNOUNCE,
    "windows": DISPATCH_ONLY + f"steps.ver.outputs.release == 'true' && {ALLOW_ANNOUNCE}",
}
READ = {"contents": "read"}
WRITE = {"contents": "write"}

CLIENT_CHECKS = ".github/build-requests/client-checks.txt"
PUSH_PATHS = {
    "ios": ("ios/**", "windows/src/i18n/**", ".github/workflows/ios.yml", CLIENT_CHECKS),
    "android": ("android/**", "windows/src/i18n/**", ".github/workflows/android.yml", CLIENT_CHECKS),
    "windows": ("windows/**", "shared/settings-profile*.ts", ".github/workflows/windows.yml", CLIENT_CHECKS, ".github/release-requests/windows.txt"),
    "site": ("site/**", "shared/settings-profile*.ts", "updates/**", "brand/**", "windows/src/lib/subscription.ts",
             "windows/src/lib/share-link.ts", ".github/workflows/site.yml"),
    "server": ("server/**", ".github/workflows/server.yml", "updates/flags-vectors.json", "updates/signing-vectors.json"),
}
PR_PATHS = {label: tuple(path for path in PUSH_PATHS[label] if path != CLIENT_CHECKS)
            for label in ("ios", "android", "server")}
PREVIEWS = {"ios": ("translations", "test", "build"), "android": ("scripts", "build"),
            "windows": ("preview",), "site": ("preview",), "server": ("test",)}
WRITERS = {"ios": "release", "android": "release", "windows": "build", "site": "build"}
ACCESS_ENV = "SONAR_ENFORCE_BUILD_ACCESS"
ACCESS_FLAG = "inputs.refresh_latest != true && inputs.announce != true && vars.SONAR_ENFORCE_BUILD_ACCESS == '1' && '1' || ''"
ACCESS_STEPS = {
    "ios": ("build", "xcodebuild archive", "${{ " + MANUAL_PUBLISH + " && " + ACCESS_FLAG + " }}"),
    "android": ("release", "./gradlew assembleRelease", "${{ " + ACCESS_FLAG + " }}"),
    "windows": ("build", "npx tauri build", "${{ " + ACCESS_FLAG + " }}"),
}
SAMPLES = {"ios": "ios/Sonar/App.swift", "android": "android/app/build.gradle.kts",
           "windows": "windows/src/index.ts", "site": "site/src/index.astro", "server": "server/sonar/web.py"}
RELEASE = re.compile(r"\bgh\s+release\s+(create|upload|edit|delete)\b")
ANNOUNCE = re.compile(r"/api/updates/ci\b")
PUBLISH = re.compile(f"{RELEASE.pattern}|{ANNOUNCE.pattern}|deploy-pages")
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
    gate = jobs["request"]
    require(gate.get("if") == WINDOWS_REQUEST and gate.get("permissions") == READ
            and gate.get("outputs") == {"approved": "${{ steps.request.outputs.approved }}",
                                        "source": "${{ steps.request.outputs.source }}",
                                        "route": "${{ steps.request.outputs.route }}"}
            and gate.get("steps") == [
                {"uses": "actions/checkout@v5", "with": {"fetch-depth": "0", "persist-credentials": "false"}},
                {"id": "request", "shell": "bash",
                 "env": {"EVENT_BEFORE": "${{ github.event.before }}",
                         "AUTO_CANDIDATE": "${{ vars.SONAR_ENFORCE_BUILD_ACCESS == '1' && '1' || '' }}"},
                 "run": WINDOWS_REQUEST_SCRIPT},
            ], "Windows candidate gate must validate trusted pushes with read-only permissions and explicit rollout")
    _checks_only("windows/request", workflow, gate)
    require("concurrency" not in workflow
            and jobs["build"].get("concurrency") == {"group": "windows-release-main", "cancel-in-progress": "false"}
            and jobs["preview"].get("concurrency") == {"group": "windows-preview-${{ github.ref }}", "cancel-in-progress": "false"},
            "Windows previews and releases cannot replace pending jobs in each other's queue")
    require(all(jobs[job].get("needs") == "request" for job in ("build", "preview")),
            "Windows jobs must depend on the request validation")
    require(jobs["build"].get("env") == {"SOURCE_SHA": "${{ needs.request.outputs.source || github.sha }}"},
            "Windows release source must come from the verified request or manual ref")
    main_steps = jobs["build"]["steps"]
    preview_steps = jobs["preview"]["steps"]
    stop = next(i for i, step in enumerate(main_steps) if step.get("id") == "ver")
    main_ver = main_steps[stop]
    preview_ver = next(step for step in preview_steps if step.get("id") == "ver")
    # Keep setup and tests the same; only manual publication validates an optional SHA.
    prefix = [step for step in main_steps[:stop] if step.get("id") != "target"]
    target = [step for step in main_steps[:stop] if step.get("id") == "target"]
    checkout = copy.deepcopy(prefix[0])
    require(checkout["with"].pop("ref", None) == "${{ env.SOURCE_SHA }}",
            "Windows signed checkout must use the verified source")
    require([checkout, *prefix[1:]] == preview_steps[:preview_steps.index(preview_ver)], "Windows preview must run the same checks/tests as main")
    require(len(target) == 1 and target[0].get("env", {}).get("EXPECTED_SHA") == "${{ inputs.expected_sha }}" and
            '&& "$EXPECTED_SHA" == "$SOURCE_SHA"' in target[0].get("run", "") and
            '"$(git rev-parse HEAD)" == "$SOURCE_SHA"' in target[0].get("run", "") and
            all(step.get("with", {}).get("persist-credentials") == "false" for step in prefix[:1]),
            "Windows candidate: validate SHA before setup and don't persist GitHub credentials")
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
            and "secrets.TAURI_SIGNING_PRIVATE_KEY" in signed[0].get("env", {}).get("TAURI_SIGNING_PRIVATE_KEY", "")
            and 'test -n "$SONAR_UPDATE_CI_PUBLIC_KEYS" && test -n "$SONAR_UPDATE_DECISION_PUBLIC_KEYS"' in signed[0]["run"],
            "Windows main build needs signing and both trust-key sets")
    require(signed[0].get("env", {}).get("CANDIDATE_ROUTE") == "${{ needs.request.outputs.route }}" and
            'if [[ "$CANDIDATE_ROUTE" == "automatic" ]]; then' in signed[0]["run"] and
            '[[ "$SONAR_ENFORCE_BUILD_ACCESS" == "1" ]]' in signed[0]["run"].split("fi", 1)[0] and
            "exit 1" in signed[0]["run"].split("fi", 1)[0],
            "Windows automatic candidate must compile with build access enabled")
    publish = [s for s in main_steps if PUBLISH.search(s.get("run", ""))]
    require(len(publish) == 3 and all("steps.ver.outputs.release == 'true'" in s.get("if", "") for s in publish),
            "Windows GitHub release, optional latest and server announcement must retain the release output gate")
    aliases = [step for step in publish if re.search(r"gh release (?:create|upload) windows-latest\b", step["run"])]
    require(len(aliases) == 1 and aliases[0].get("if") == WINDOWS_REFRESH,
            "Windows latest alias requires its own explicit opt-in")
    candidates = [step for step in publish if RELEASE.search(step["run"]) and step not in aliases]
    require(len(candidates) == 1 and "--latest=false" in candidates[0]["run"] and
            "--prerelease" in candidates[0]["run"] and "sonar-artifact.jws" in candidates[0]["run"] and
            '$EXE.sig' in candidates[0]["run"] and
            'git ls-remote --tags origin "$tag_ref" "$tag_ref^{}"' in candidates[0]["run"] and '--target "$SOURCE_SHA"' in candidates[0]["run"] and
            '[[ "$resolved" == "$SOURCE_SHA" ]]' in candidates[0]["run"],
            "Windows candidate must contain both signatures and never become GitHub Latest")


def _windows_latest_eligible(job: dict, step: dict, event: str, ref: str, publish: bool,
                             refresh_latest: bool, release_ready: bool, route: str | None = None) -> bool:
    require(step.get("if") == WINDOWS_REFRESH, "Windows latest alias requires its own explicit opt-in")
    return event == "workflow_dispatch" and _eligible(job, event, ref, publish, route) and refresh_latest and release_ready


def _build_access_opt_in(label: str, workflow: dict) -> None:
    jobs = workflow["jobs"]
    candidates = [(job_name, step) for job_name, job in jobs.items() for step in job["steps"]
                  if ACCESS_ENV in step.get("env", {})]
    require(all(ACCESS_ENV not in job.get("env", {}) for job in jobs.values()) and len(candidates) == 1,
            f"{label}: build access flag must be scoped to one packaging step")
    [(job_name, step)] = candidates
    candidate_job, command, expression = ACCESS_STEPS[label]
    body = step.get("run", "")
    require(job_name == candidate_job and command in body and step["env"][ACCESS_ENV] == expression,
            f"{label}: build access requires an explicit 1 on candidate builds only")
    if label == "ios":
        require('SONAR_ENFORCE_BUILD_ACCESS="$SONAR_ENFORCE_BUILD_ACCESS"' in body and
                "Print :SonarEnforceBuildAccess" in body,
                "ios: pass and verify build access in the archived application")


def _mobile_latest_eligible(label: str, job: dict, step: dict, event: str, ref: str, publish: bool,
                            refresh_latest: bool, release_ready: bool, *, matches_sha: bool = True,
                            has_key: bool = True) -> bool:
    require(step.get("if") == MOBILE_REFRESH[label], f"{label}: latest alias requires its own explicit opt-in")
    return (event == "workflow_dispatch" and _eligible(job, event, ref, publish, matches_sha=matches_sha)
            and refresh_latest and release_ready and (has_key or label != "android"))


def _mobile_candidate(label: str, job: dict) -> dict:
    steps = job["steps"]
    aliases = [step for step in steps if re.search(rf"gh release (?:create|upload|edit) {label}-latest\b",
                                                  step.get("run", ""))]
    require(len(aliases) == 1 and aliases[0].get("if") == MOBILE_REFRESH[label],
            f"{label}: latest alias requires its own explicit opt-in and a ready candidate")
    candidates = [s for s in steps if s.get("id") == "candidate"]
    require(len(candidates) == 1 and steps.index(candidates[0]) < steps.index(aliases[0]),
            f"{label}: prepare the candidate before refreshing latest")
    candidate = candidates[0]
    body = candidate.get("run", "")
    require(candidate.get("if") == ("env.HAS_KEY == 'true'" if label == "android" else MAIN_ONLY)
            and candidate.get("env", {}).get("CANDIDATE_ONLY") == "${{ !inputs.refresh_latest && !inputs.announce }}",
            f"{label}: signed candidate must stay in the guarded release job")
    require('gh release create "$TAG"' in body and '--target "$GITHUB_SHA"' in body
            and '--prerelease --latest=false' in body and 'sign-artifact.mjs' in body and 'sonar-artifact.jws' in body
            and '"$CANDIDATE_ONLY" == true && -z "$SONAR_UPDATE_CI_PRIVATE_KEY"' in body
            and '[[ "$resolved" == "$GITHUB_SHA" ]]' in body and 'echo "ready=true" >> "$GITHUB_OUTPUT"' in body,
            f"{label}: candidate must retain signing, SHA binding and prerelease-only creation")
    return aliases[0]


def _client_announcement(label: str, job: dict) -> dict:
    steps = job["steps"]
    posts = [i for i, step in enumerate(steps) if ANNOUNCE.search(step.get("run", ""))]
    require(len(posts) == 1, f"{label}: expected exactly one server announcement step")
    post = posts[0]
    require(any(RELEASE.search(step.get("run", "")) for step in steps[:post]),
            f"{label}: GitHub publication must precede server announcement")
    require(steps[post].get("if") == ANNOUNCE_GUARDS[label],
            f"{label}: server announcement must require explicit announce and existing release prerequisites")
    return steps[post]


def _inputs(workflow: dict, label: str) -> None:
    dispatch = workflow["on"]["workflow_dispatch"]
    inputs = dispatch.get("inputs") if isinstance(dispatch, dict) else None
    boolean = {"publish", "announce", "refresh_latest"}
    require(isinstance(inputs, dict) and set(inputs) == boolean | {"expected_sha"},
            f"{label}: unexpected manual inputs")
    for key in boolean:
        spec = inputs[key]
        require(isinstance(spec, dict) and spec.get("type") == "boolean" and spec.get("default") == "false",
                f"{label}: {key} must be a boolean defaulting to false")
    if label in CLIENTS:
        require(inputs["expected_sha"].get("type") == "string" and inputs["expected_sha"].get("default") == "",
                f"{label}: optional SHA is supplied explicitly")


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


def _eligible(job: dict, event: str, ref: str, publish: bool = False, route: str | None = None,
              *, matches_sha: bool = True) -> bool:
    condition = job.get("if")
    if condition is None:
        return True
    if condition == MAIN_ONLY:
        return ref == MAIN
    if condition == PREVIEW_ONLY:
        return ref != MAIN
    if condition == WINDOWS_REQUEST:
        return event == "push" and ref == MAIN
    if condition == MOBILE_RELEASE:
        return event == "workflow_dispatch" and ref == MAIN and publish and matches_sha
    if condition in (WINDOWS_SIGN, WINDOWS_PREVIEW):
        manual_release = event == "workflow_dispatch" and ref == MAIN and publish
        verified_push = event == "push" and ref == MAIN and route in ("request", "automatic")
        if condition == WINDOWS_PREVIEW:
            return not (manual_release or verified_push)
        return manual_release or (condition == WINDOWS_SIGN and verified_push)
    raise GateError(f"unrecognized job guard: {condition}")


def _announcement_eligible(
    label: str, job: dict, step: dict, event: str, ref: str,
    publish: bool, announce: bool, release_ready: bool, route: str | None = None,
    *, matches_sha: bool = True, has_key: bool = True,
) -> bool:
    condition = step.get("if")
    require(condition == ANNOUNCE_GUARDS[label], f"{label}: unrecognized announcement guard: {condition}")
    return (event == "workflow_dispatch" and _eligible(job, event, ref, publish, route, matches_sha=matches_sha)
            and announce and release_ready and (has_key or label != "android"))


def check(workflows: dict[str, dict]) -> int:
    client_posts = {}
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
        if label in CLIENTS:
            _inputs(workflow, label)
            _build_access_opt_in(label, workflow)

        require(workflow.get("permissions") == READ and "env" not in workflow,
                f"{label}: workflow defaults must not provide write permissions or shared environment")
        jobs = workflow["jobs"]
        writer = WRITERS.get(label)
        previews = PREVIEWS[label]
        require(set(jobs) == set(previews) | ({writer} if writer else set()) | ({"request"} if label == "windows" else set()), f"{label}: unexpected job")
        for job_name in previews:
            job = jobs[job_name]
            need = {"windows": WINDOWS_PREVIEW, "site": PREVIEW_ONLY}.get(label)
            require(job.get("if") == need, f"{label}/{job_name}: preview job guard changed")
            _checks_only(f"{label}/{job_name}", workflow, job)
        if writer:
            job = jobs[writer]
            need = WINDOWS_SIGN if label == "windows" else MOBILE_RELEASE if label in CLIENTS else MAIN_ONLY
            require(job.get("if") == need and job.get("permissions") == WRITE, f"{label}: main writer guard/permission")
            require(any(PUBLISH.search(s.get("run", "")) for s in job["steps"]), f"{label}: old main publish path absent")
            require(job.get("environment") == (None if label == "site" else "default"),
                    f"{label}: main release environment changed")
            if label in CLIENTS:
                client_posts[label] = _client_announcement(label, job)
                if label in MOBILE_HAS_KEY:
                    _mobile_candidate(label, job)

    _windows(workflows["windows"])
    require(workflows["site"].get("concurrency") == {"group": SITE_GROUP, "cancel-in-progress": "false"},
            "Site preview must not share the main publication queue")
    site = workflows["site"]["jobs"]
    main_site = next(i for i, step in enumerate(site["build"]["steps"]) if PUBLISH.search(step.get("run", "")))
    preview_site = copy.deepcopy(site["preview"]["steps"])
    preview_site[0].pop("with")
    require(site["build"]["steps"][:main_site] == preview_site, "Site preview tests/build must match main")

    checked = 0
    for label, workflow in workflows.items():
        jobs = workflow["jobs"]
        for event, ref, path, publish, announce in product(
            ("push", "pull_request", "workflow_dispatch"), (MAIN, DEV, WORK, TAG, PULL),
            (SAMPLES[label], f".github/workflows/{label}.yml", "docs/UNRELATED.md"), (False, True), (False, True),
        ):
            started = _triggers(workflow, event, ref, path)
            eligible = {name for name, job in jobs.items() if started and _eligible(job, event, ref, publish)}
            case = f"{label}/{event}/{ref}/{path}/publish={publish}/announce={announce}"
            expected_writer = started and ref == MAIN and (
                (label == "site" and event in ("push", "workflow_dispatch"))
                or (label in CLIENTS and event == "workflow_dispatch" and publish)
            )
            require((WRITERS.get(label) in eligible) == expected_writer, f"unexpected writer: {case}")
            if label == "windows":
                expected_preview = started and not expected_writer
            elif label == "site":
                expected_preview = started and ref != MAIN
            else:
                expected_preview = started
            previews = set(PREVIEWS[label])
            require(previews & eligible == (previews if expected_preview else set()),
                    f"unexpected preview checks: {case}")
            if label in CLIENTS:
                for release_ready in (False, True):
                    actual = started and _announcement_eligible(
                        label, jobs[WRITERS[label]], client_posts[label], event, ref, publish, announce, release_ready,
                    )
                    expected = expected_writer and announce and release_ready
                    require(actual == expected, f"unexpected server announcement: {case}/release_ready={release_ready}")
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
    print(f"Preview permissions and release guards OK ({cases} event/ref/path/input cases).")
