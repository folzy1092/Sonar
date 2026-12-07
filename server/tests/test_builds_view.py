"""Группировка сборок по платформе, каналу и веткам версий (WEB_ACCOUNT Э9)."""
from sonar import builds_view as V
from sonar.builds import Build


def mk(version, *, platform="windows", channel="dev", build=None, at=1, revoked=False, tag=None):
    tag = tag or (f"windows-v{version}" if platform == "windows" else f"ios-build-{build}")
    return Build(id=at, platform=platform, channel=channel, tag=tag, version=version, build=build, notes={},
                 signature=None, file="f", size=1, sha256="x", published_at=at, published_by="t", revoked=revoked)


def versions(branch):
    return [b.version for b in branch["builds"]]


def test_one_branch_sorted_by_z_fresh_first():
    got = V.group([mk("1.2.1", at=1), mk("1.2.3", at=2), mk("1.2.2", at=3)], "windows", "dev")
    assert [g["branch"] for g in got] == ["1.2.x"] and versions(got[0]) == ["1.2.3", "1.2.2", "1.2.1"]


def test_several_branches_fresh_branch_first():
    got = V.group([mk("1.1.4"), mk("1.2.0", at=2), mk("0.9.9", at=3)], "windows", "dev")
    assert [g["branch"] for g in got] == ["1.2.x", "1.1.x", "0.9.x"]


def test_branch_1_10_is_above_1_9():
    got = V.group([mk("1.9.5"), mk("1.10.0", at=2)], "windows", "dev")
    assert [g["branch"] for g in got] == ["1.10.x", "1.9.x"]


def test_z_is_compared_as_number():
    got = V.group([mk("1.2.9"), mk("1.2.10", at=2)], "windows", "dev")
    assert versions(got[0]) == ["1.2.10", "1.2.9"]


def test_windows_build_number_does_not_enter_the_branch():
    got = V.group([mk("1.2.3+45"), mk("1.2.3+50", at=2), mk("1.2.3-b7", at=3)], "windows", "dev")
    assert [g["branch"] for g in got] == ["1.2.x"]
    assert versions(got[0]) == ["1.2.3+50", "1.2.3+45", "1.2.3-b7"]    # одна версия — по номеру сборки


def test_ios_same_version_different_builds_by_build_number():
    rows = [mk("0.4.0", platform="ios", build=1100, at=1), mk("0.4.0", platform="ios", build=1108, at=2)]
    got = V.group(rows, "ios", "dev")
    assert [b.build for b in got[0]["builds"]] == [1108, 1100]


def test_old_windows_tags_with_ci_counter_still_group():
    got = V.group([mk("0.4.354"), mk("0.4.12", at=2)], "windows", "dev")
    assert got[0]["branch"] == "0.4.x" and versions(got[0]) == ["0.4.354", "0.4.12"]


def test_filters_by_platform_and_channel():
    rows = [mk("1.0.0"), mk("1.0.1", channel="beta"), mk("0.4.0", platform="ios", build=5)]
    assert [g["branch"] for g in V.group(rows, "windows", "beta")] == ["1.0.x"]
    assert V.group(rows, "windows", "release") == [] and V.group(rows, "android", "dev") == []


def test_unparsable_version_goes_last_in_other_branch():
    got = V.group([mk("abc", tag="windows-vabc"), mk("0.1.0", at=2)], "windows", "dev")
    assert [g["branch"] for g in got] == ["0.1.x", V.OTHER]


def test_released_in_lists_channels_where_the_build_already_is():
    rows = [mk("1.2.3", channel="dev", at=1), mk("1.2.3", channel="beta", at=2), mk("1.2.4", channel="dev", at=3),
            mk("1.2.2", channel="release", at=4, revoked=True)]
    got = V.group(rows, "windows", "dev")[0]["released_in"]
    assert got == {"windows-v1.2.4": ["dev"], "windows-v1.2.3": ["beta", "dev"]}
    assert V.group(rows, "windows", "release")[0]["released_in"] == {"windows-v1.2.2": []}   # отозванная — нигде не выпущена


def test_released_in_does_not_mix_platforms():
    rows = [mk("1.0.0", platform="windows"), mk("1.0.0", platform="ios", build=1, tag="windows-v1.0.0", channel="beta")]
    assert V.group(rows, "windows", "dev")[0]["released_in"] == {"windows-v1.0.0": ["dev"]}


def test_fresh_skips_revoked():
    branch = V.group([mk("1.2.3", at=2, revoked=True), mk("1.2.2", at=1)], "windows", "dev")[0]
    assert V.fresh(branch).version == "1.2.2"
    only_revoked = V.group([mk("1.2.3", revoked=True)], "windows", "dev")[0]
    assert V.fresh(only_revoked) is None


def test_count_label_declension():
    assert [V.count_label(n) for n in (1, 2, 4, 5, 11, 12, 14, 21, 22, 25, 111)] == [
        "1 сборка", "2 сборки", "4 сборки", "5 сборок", "11 сборок", "12 сборок", "14 сборок", "21 сборка",
        "22 сборки", "25 сборок", "111 сборок"]


def test_branch_title():
    branch = V.group([mk(f"1.1.{i}", at=i) for i in range(5)], "windows", "dev")[0]
    assert V.branch_title(branch) == "1.1.x — 5 сборок"


def test_releasable_to():
    assert V.releasable_to("dev") == ("beta", "release") and V.releasable_to("beta") == ("release",)
    assert V.releasable_to("release") == ()
