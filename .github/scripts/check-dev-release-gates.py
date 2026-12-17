"""Static check for preview-branch publication guards; no GitHub credentials or workflow runs.

Requires PyYAML. Run from any path: python .github/scripts/check-dev-release-gates.py.
"""
from pathlib import Path
import fnmatch
import itertools
import re
import sys

import yaml


MAIN = "refs/heads/main"
DEV = "refs/heads/dev"
WORK = "refs/heads/sonar-goal-release-gates"
GH_WRITES = re.compile(r"\bgh\s+release\s+(create|upload|edit|delete)\b")
SERVER_POST = re.compile(r"https://try-sonar\.ru/api/updates/ci\b")


def main_gate(condition: str) -> bool:
    terms = [term.strip() for term in condition.split("&&")]
    return "github.ref == 'refs/heads/main'" in terms


def check(workflows: dict[str, dict]) -> None:
    for name in ("ios", "android", "windows", "site"):
        workflow = workflows[name]
        triggers = workflow["on"]
        assert triggers["push"]["branches"] == ["main", "dev"], name
        assert "workflow_dispatch" in triggers, name
        assert not any(fnmatch.fnmatchcase(WORK.removeprefix("refs/heads/"), pattern)
                       for pattern in triggers["push"]["branches"]), name
        assert ".github/workflows/" + name + ".yml" in triggers["push"]["paths"], name

        publishes = []
        for job in workflow["jobs"].values():
            for step in job.get("steps", []):
                command = step.get("run", "")
                if not GH_WRITES.search(command) and not SERVER_POST.search(command):
                    continue
                publishes.append(step["name"])
                if name != "windows":
                    assert main_gate(job.get("if", "")) or main_gate(step.get("if", "")), step["name"]
                else:
                    assert "steps.ver.outputs.release == 'true'" in step["if"], step["name"]
        assert publishes, name

    windows = workflows["windows"]["jobs"]["build"]["steps"]
    calculation = next(step["run"] for step in windows if step.get("id") == "ver")
    deny = re.search(r'if \[ "\$\{\{ github\.ref \}\}" != "([^"]+)" \]; then\s+'
                     r'echo "release=false" >> "\$GITHUB_OUTPUT"\s+elif gh release view .*?; then\s+'
                     r'(?:[^\n]+\n)+?else\s+echo "release=true"', calculation)
    assert deny is not None, "Windows must deny non-main refs before any release decision"
    for event, ref, existing in itertools.product(("push", "workflow_dispatch"), (MAIN, DEV, WORK), (False, True)):
        release = ref == deny[1] and not existing
        assert release == (ref == MAIN and not existing), (event, ref, existing)

    assert workflows["android"]["jobs"]["release"]["if"] == (
        "github.event_name == 'push' && github.ref == 'refs/heads/main'"
    ), "Android release behavior on main and PR must remain unchanged"


if __name__ == "__main__":
    if len(sys.argv) != 1:
        raise SystemExit("Usage: python .github/scripts/check-dev-release-gates.py")
    root = Path(__file__).resolve().parents[2]
    selected = {
        name: yaml.load((root / ".github" / "workflows" / f"{name}.yml").read_text(encoding="utf-8"),
                        Loader=yaml.BaseLoader)
        for name in ("ios", "android", "windows", "site")
    }
    check(selected)
    print("Preview refs cannot reach current GitHub release writes or server announcements.")
