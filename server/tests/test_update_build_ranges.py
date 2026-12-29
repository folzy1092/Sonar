"""User-visible copy must describe the installed→offered artifact, never a guess from CI."""
import pytest

from sonar import release_notes as notes
from test_build_channels import login
from test_signed_updates_api import known_build, signed_releases  # noqa: F401
from test_builds import TAGS, android_release, client, gh, ios_release, pub, win_release  # noqa: F401


def tag(platform, number):
    return f"windows-v1.2.0+{number}" if platform == "windows" else f"{platform}-build-{number}"


def edge(prev, text):
    return {"from": prev, "version": "1.2.0", "notes": {"ru": {"fixed": [text]}, "en": {"fixed": [text]}}}


@pytest.mark.parametrize("platform", ["ios", "android", "windows"])
def test_one_step_skip_hole_rollback_and_cross_platform(monkeypatch, platform):
    old, font, scroll, missing = (tag(platform, i) for i in [51, 53, 56, 57])
    records = {font: edge(old, "Исправлен шрифт."), scroll: edge(font, "Исправлена прокрутка.")}
    monkeypatch.setattr(notes, "_build_deltas", lambda: {platform: records})
    one = "Исправлено:\n- Исправлен шрифт."
    assert notes.build_range(platform, old, font, "1.2.0")["ru"] == one
    assert notes.candidate_body(platform, "1.2.0", font) == one
    assert notes.build_range(platform, old, scroll, "1.2.0")["ru"] == "Исправлено:\n- Исправлена прокрутка.\n- Исправлен шрифт."
    for start, target in [(font, font), (scroll, old), (tag(platform, 52), scroll), (old, missing), (".", scroll)]:
        assert notes.build_range(platform, start, target, "1.2.0") == {}
    assert notes.build_range(platform, old, scroll, "1.1.1") == {}
    assert notes.build_range("windows" if platform == "ios" else "ios", old, scroll, "1.2.0") == {}
    assert notes.candidate_body(platform, "1.2.0", missing) == notes._EMPTY_BODY


@pytest.mark.parametrize("platform,baseline,prev,target", [
    ("windows", "windows-v1.1.1+424", "windows-v1.2.0+612", "windows-v1.2.0+615"),
    ("android", "android-build-1492", "android-build-3050", "android-build-3059"),
    ("ios", "ios-build-1492", "ios-build-3050", "ios-build-3059"),
])
def test_public_summary_distinct_from_candidate(platform, baseline, prev, target):
    assert "Сохрани очередь" in notes.build_range(platform, baseline, target, "1.2.0", public=True)["ru"]
    assert notes.build_range(platform, baseline, target, "1.2.0") == {}
    assert "Сохрани очередь" not in notes.build_range(platform, prev, target, "1.2.0", public=True)["ru"]
    # Последний GitHub-тег 1.1.1 не обязательно опубликован в публичном канале.
    nonpublic = {"windows": "windows-v1.1.1+430", "ios": "ios-build-1533", "android": "android-build-1574"}[platform]
    assert notes.build_range(platform, nonpublic, target, "1.2.0", public=True) == {}
    rendered = notes.build_range(platform, baseline, target, "1.2.0", public=True)
    for forbidden in ("Сравни два плейлиста", "Compare two playlists", "сохранить версию", "Save a version", "редактор энергии", "manual energy editor"):
        assert all(forbidden not in copy for copy in rendered.values())


@pytest.mark.parametrize("platform,installed,target", [
    ("windows", "1.1.1+424", "windows-v1.2.0+615"),
    ("ios", "1492", "ios-build-3059"),
    ("android", "1492", "android-build-3059"),
])
def test_public_111_installed_feed_shows_reviewed_120_summary(client, con, tmp_path, gh, platform, installed, target):
    gh.by_tag[target] = (win_release(target) if platform == "windows" else
                         (ios_release if platform == "ios" else android_release)(target, "1.2.0"))
    pub(con, tmp_path, gh, target)
    headers = {"X-Sonar-Installed": installed} if platform == "windows" else {}
    params = {"lang": "ru"} if platform == "windows" else {"installed": installed, "lang": "ru"}
    response = client.get(f"/api/updates/{platform}/release.json", headers=headers, params=params)
    assert response.status_code == 200 and "no-store" in response.headers["Cache-Control"]
    body = response.json()
    assert body["notes_scope"] == "installed_range"
    assert body["notes"] == notes.curated_notes(platform, "1.2.0", target)["ru"]
    assert "Сохрани очередь" in body["notes"] and "Сравни два плейлиста" not in body["notes"]
    assert "removed" in body["sections"]


@pytest.mark.parametrize("platform", ["windows", "ios", "android"])
def test_real_app_feed_keeps_artifact_and_only_changes_visible_text(client, con, tmp_path, gh, monkeypatch, platform):
    source, target = tag(platform, 3100), tag(platform, 3101)
    gh.by_tag[target] = (win_release(target) if platform == "windows" else
                         (ios_release if platform == "ios" else android_release)(target, "1.2.0"))
    pub(con, tmp_path, gh, target, notes={"ru": "CI: internal log", "en": "CI: internal log"})
    monkeypatch.setattr(notes, "_build_deltas", lambda: {platform: {target: edge(source, "Исправлен шрифт.")}})
    path = f"/api/updates/{platform}/release.json"
    baseline = client.get(path).json()
    def feed(installed):
        return client.get(path, headers={"X-Sonar-Installed": f"1.2.0+{installed}"},
                          params={"installed": installed, "lang": "ru-RU"})
    res = feed(3100)
    assert res.status_code == 200 and "no-store" in res.headers["Cache-Control"]
    changed = res.json()
    assert changed["notes_scope"] == "installed_range"
    assert changed["notes"] == "Исправлено:\n- Исправлен шрифт."
    assert changed["sections"] == {"fixed": ["Исправлен шрифт."]}
    for key in ("notes_scope", "sections", "notes", "installed_at"):
        baseline.pop(key, None)
        changed.pop(key, None)
    assert baseline == changed
    unknown = feed(3099).json()
    assert unknown["notes"] == "" and "sections" not in unknown
    row = client.get(f"/api/updates/{platform}/history?steps=1&lang=ru").json()
    assert row["notes_scope"] == "steps" and row["items"][0]["notes"] == "Исправлено:\n- Исправлен шрифт."


@pytest.mark.parametrize("platform,baseline,later", [
    ("windows", "windows-v1.1.1+424", "windows-v1.1.1+430"),
    ("ios", "ios-build-1492", "ios-build-1533"),
    ("android", "android-build-1492", "android-build-1574"),
])
def test_archive_uses_published_111_tag(client, con, tmp_path, gh, platform, baseline, later):
    gh.by_tag[baseline] = (win_release(baseline) if platform == "windows" else
                           (ios_release if platform == "ios" else android_release)(baseline, "1.1.1"))
    pub(con, tmp_path, gh, baseline)
    response = client.get(f"/api/updates/{platform}/history?steps=1&lang=ru")
    assert response.status_code == 200
    assert "Найти текст заново" in response.json()["items"][0]["notes"]
    assert notes.archived_public_notes(platform, "1.1.1", later) == {}


def test_verified_old_public_cards_remain_in_archive():
    assert notes.archived_public_notes("ios", "1.1.1", "ios-build-1534") == {}
    assert "Удалённые треки" in notes.archived_public_notes("ios", "1.1.0", "ios-build-1484")["ru"]

@pytest.mark.parametrize("letters,omitted", [(11000, False), (20000, True)])
def test_long_unicode_range_never_blocks_a_signed_update(client, con, tmp_path, gh, signed_releases, monkeypatch, letters, omitted):
    target = TAGS[0]
    signed_releases[0](target, 2000)
    pub(con, tmp_path, gh, target)
    known_build(con, "windows", "windows-v0.1.8", 500, "0.1.8")
    a = {"version": "0.1.9", "from": "windows-v0.1.8", "notes": {"ru": {"added": ["Ж" * letters]}}}
    b = {"version": "0.1.10", "from": "windows-v0.1.9", "notes": {"ru": {"fixed": ["Я" * letters]}}}
    monkeypatch.setattr(notes, "_build_deltas", lambda: {"windows": {"windows-v0.1.9": a, target: b}})
    res = client.get("/api/updates/signed/windows/release.json?installed=0.1.8&lang=ru")
    body = res.json()
    assert res.status_code == 200 and len(res.content) <= 64 * 1024
    assert body["artifact"] and body["decision"] and body["signature"]
    assert bool(body["notes"]) != omitted and "sections" not in body
    assert (body.get("notes_omitted") == "too_long") is omitted


def test_old_beta_client_does_not_merge_an_unverified_version_card(client, con, tmp_path, gh):
    tester = login(con, "old_tester", "test1", beta=1)
    target = "ios-build-3123"
    gh.by_tag[target] = ios_release(target, "1.2.0")
    pub(con, tmp_path, gh, target, "beta", notes={"ru": "CI: internal log", "en": "CI: internal log"})
    row = client.get("/api/updates/ios/history?channel=beta&lang=ru", headers=tester).json()["items"][0]
    assert row["build"] == 3123 and row["notes"] == "" and "sections" not in row
