"""GitHub Actions inventory uses fixture responses only: no downloads, selection, or publication."""
import asyncio

import pytest

from sonar import actions_inbox, builds
from sonar.bot import publishing
from test_publishing import STRANGER, buttons, ctx, press, query  # noqa: F401

REPO = {"id": 55, "full_name": builds.REPO}
SHA = "a" * 40


def run(number=100, platform="ios", **overrides):
    return {"id": number, "repository": REPO, "head_repository": REPO,
            "path": f".github/workflows/{platform}.yml", "status": "completed", "conclusion": "success",
            "event": "push", "head_sha": SHA, "head_branch": "dev", **overrides}


def archive(name="Sonar-ios-1718", run_id=100, number=200, **overrides):
    return {"id": number, "name": name, "size_in_bytes": 1000, "expired": False,
            "workflow_run": {"id": run_id, "head_sha": SHA, "head_branch": "dev",
                             "repository_id": REPO["id"], "head_repository_id": REPO["id"]},
            **overrides}


@pytest.mark.parametrize("platform,name,unrelated", [
    ("ios", "Sonar-ios-1718", ("Sonar-ios-dsym-1718", "SonarProbe-IPA", "xcodebuild-build")),
    ("android", "sonar-android-debug-104", ("sonar-android-test-reports-104", "Sonar-ios-1718")),
    ("windows", "sonar-windows-1.2.0-b446", ("sonar-windows-latest", "sonar-android-debug-104")),
])
def test_artifacts_match_platform_and_exact_successful_run(platform, name, unrelated):
    calls = []
    revoked = archive(name, number=202, expired=True)
    other_commit = archive(name, number=203)
    other_commit["workflow_run"]["head_sha"] = "b" * 40
    wrong_run = archive(name, run_id=102, number=204)

    async def get(url):
        calls.append(url)
        if "/workflows/" in url:
            return {"workflow_runs": [run(100, platform), run(101, platform, conclusion="failure"),
                                      run(102, platform, head_branch="topic"), run(103, platform, event="pull_request"),
                                      run(104, platform, head_repository={**REPO, "id": 66}),
                                      run(105, platform, path=".github/workflows/dependency.yml")]}
        return {"artifacts": [archive(name, number=200), revoked, other_commit, wrong_run] +
                [archive(other, number=210+i) for i, other in enumerate(unrelated)]}

    rows, more, partial = asyncio.run(actions_inbox.page(get, platform, 4))
    assert calls == [f"{builds.API}/actions/workflows/{platform}.yml/runs?status=success&per_page=6&page=4",
                     f"{builds.API}/actions/runs/100/artifacts?per_page=30"]
    assert more and not partial
    assert rows == [actions_inbox.Archive(name, 100, 200, "dev", SHA)]
    assert rows[0].url == f"https://github.com/{builds.REPO}/actions/runs/100/artifacts/200"


def test_failed_or_ambiguous_run_does_not_hide_other_good_archive():
    async def get(url):
        if "/workflows/" in url:
            return {"workflow_runs": [run(i) for i in (100, 101, 102)]}
        if "/runs/101/" in url:
            raise builds.BuildError("github")
        if "/runs/102/" in url:
            return {"artifacts": [archive(run_id=102, number=i) for i in (201, 202)]}
        return {"artifacts": [archive()]}

    rows, more, partial = asyncio.run(actions_inbox.page(get, "ios", 1))
    assert [a.artifact for a in rows] == [200]
    assert not more and partial


@pytest.mark.parametrize("has_candidate", [False, True])
def test_owner_picker_only_reads_releases(ctx, con, has_candidate):
    if not has_candidate:
        ctx.github.by_tag.clear()
    calls = []

    async def fake(platform, page):
        calls.append((platform, page))
        return [actions_inbox.Archive("Sonar-ios-1718", 100, 200, "dev", SHA)], True, False

    ctx.github.inbox_actions_page = fake
    for cmd in ("bld:in:ios:1", "bld:gh:ios"):
        assert press(ctx, cmd, STRANGER).answers == ["Только для владельца"]
        q = query(cmd)
        q.message.chat.id = -100
        asyncio.run(publishing.bld_button(q, ctx))
        assert not calls and not ctx.shower.shown
    press(ctx, "bld:in:ios:1")
    screen = ctx.shower.shown[-1]
    assert not calls
    assert "Actions" not in screen.html and "архив" not in screen.html.lower()
    assert not any(b.url for row in screen.kb for b in row)
    assert ("bld:self:ios-build-776" in buttons(screen)) == has_candidate
    assert ("сборок этой платформы нет" in screen.html) != has_candidate
    assert "bld:in:ios:2" not in buttons(screen)
    assert builds.listing(con) == [] and builds.selected_id(con, "ios", "dev") is None


def test_legacy_picker_preserves_releases_pagination_without_actions(ctx):
    async def page(number):
        return [], number == 1

    ctx.github.inbox_page = page
    press(ctx, "bld:gh:ios")
    assert "bld:in:ios:2" in buttons(ctx.shower.shown[-1])
    press(ctx, "bld:in:ios:2")
    screen = ctx.shower.shown[-1]
    assert "bld:in:ios:1" in buttons(screen)
    assert "bld:in:ios:3" not in buttons(screen)
    assert "Actions" not in screen.html
