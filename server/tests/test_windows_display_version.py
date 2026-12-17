"""Пользовательская версия Windows отдельно от номера и подписанных метаданных Tauri."""
from dataclasses import replace
from urllib.parse import unquote

from sonar.bot import people, s_builds, s_releases
from sonar.config import Settings
from test_builds import admin, client, gh, pub, win_release  # noqa: F401


def test_windows_display_does_not_change_feed_or_build_identity(client, con, tmp_path, gh):
    tag = "windows-v1.1.0+423"
    gh.by_tag[tag] = {**win_release(tag), "name": "Sonar 1.1.0 для Windows (сборка 423)",
                     "published_at": "2026-12-17T20:14:38Z"}
    b = pub(con, tmp_path, gh, tag)
    assert (b.version, b.build, b.tag) == ("1.1.0+423", 423, tag)
    assert b.display_version == "1.1.0" and b.display_label == "1.1.0 (423)"
    assert replace(b, build=None).display_label == "1.1.0 (423)"
    assert replace(b, version="1.0.418", build=None).display_label == "1.0.418"
    assert replace(b, platform="ios", version="1.1.0", build=1484).display_label == "1.1.0 (1484)"
    feed = client.get("/api/updates/windows/release.json").json()
    assert feed["version"] == "1.1.0+423"
    platform = feed["platforms"]["windows-x86_64"]
    assert platform["signature"] == b.signature
    assert tag in unquote(platform["url"])
    history = client.get("/api/updates/windows/history").json()["items"][0]
    assert (history["version"], history["build"]) == ("1.1.0+423", 423)

    admin(client, con)
    page = client.get("/admin/builds?p=windows&c=release").text
    assert '<td class="num">1.1.0</td>' in page and '<td class="num">423</td>' in page
    assert tag in page   # Идентификатор оставлен в технической колонке «Тег».

    card = s_releases.versions(Settings(data_dir=tmp_path), {"windows": b})
    assert "1.1.0</b>" in card.html and "423" not in card.html
    assert "1.1.0 (423)" in s_builds.build_published(b).html
    broadcast = people.build_html(b)
    assert "Вышла Sonar 1.1.0 для Windows" in broadcast and "423" not in broadcast
    rows = [{"tag": tag, "platform": "windows", "version": "1.1.0+423", "state": "new"}]
    gh_screen = s_builds.builds_list(rows, "windows")
    assert "1.1.0 (423)" in gh_screen.html and tag not in gh_screen.html
    assert any(btn.cb == f"bld:pub:{tag}" for row in gh_screen.kb for btn in row)
