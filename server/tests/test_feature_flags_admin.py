"""Страница «Функции» в админке: предпросмотр, подтверждение, включение обратно, откат (RELIABILITY_7 п. 6)."""
import json

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from fastapi.testclient import TestClient

from sonar import feature_flags as ff, update_keys, update_signing as signing
from sonar.db import now_ms
from test_staff import add_user, csrf, helper, site  # noqa: F401  (владелец и помощник)

PAGE = "/admin/flags"
DAY = 86_400_000


def token(client):
    return csrf(client.get(PAGE).text)


def expected(con):
    cur = ff.current(con)
    return str(cur["revision"]) if cur else "0"


def form(client, con, **over):
    data = {"csrf": token(client), "expected": expected(con), "flag": "blend", "platform": ["ios", "windows"],
            "amount": "2", "unit": "h", "reason": "сведение рвёт звук"}
    data.update(over)
    return {k: v for k, v in data.items() if v is not None}


def post(client, path, data):
    return client.post(f"{PAGE}/{path}", data=data, follow_redirects=False)


def revisions(con):
    return con.execute("SELECT COUNT(*) FROM feature_flag_revisions").fetchone()[0]


def audit(con, action):
    return [dict(r) for r in con.execute("SELECT admin, target, detail FROM admin_audit WHERE action = ?", (action,))]


def disable(site, **over):
    return post(site.owner, "set", form(site.owner, site.con, **over))


def add_session(con, uid, platform, seen, n):
    con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, created_at, last_seen_at)"
                " VALUES (?,?,?,?,?,?,?,?)", (f"d_{n}", uid, f"h{n}", f"dev{n}", "d", platform, seen, seen))


# --- доступ ---------------------------------------------------------------------------------------------------

def test_page_shows_registry_and_empty_journal(site):
    page = site.owner.get(PAGE).text
    assert "Сведение треков" in page and "снова доступна" in page and "14 дн." in page and "Folzy" in page
    assert "Журнал пуст" in page and "Функции</a>" in page


def test_not_owner_is_refused_everywhere(site):
    mira = helper(site, "server")
    data = {"csrf": csrf(mira.get("/admin/").text), "expected": "0", "flag": "blend", "platform": ["ios"],
            "amount": "1", "unit": "h", "reason": "r"}
    assert mira.get(PAGE).status_code == 403
    for path in ("preview", "set", "clear", "rollback"):
        assert post(mira, path, data).status_code == 403
    assert revisions(site.con) == 0 and audit(site.con, "feature_flag_set") == []
    assert "/flags" not in mira.get("/admin/").text


def test_anonymous_is_sent_to_login(site):
    anon = TestClient(site.app, base_url="http://testserver")
    assert anon.get(PAGE, follow_redirects=False).headers["location"].endswith("/login")
    assert anon.post(f"{PAGE}/set", data={}, follow_redirects=False).headers["location"].endswith("/login")


@pytest.mark.parametrize("path", ["preview", "set", "clear", "rollback"])
def test_missing_or_wrong_csrf_is_refused(site, path):
    data = form(site.owner, site.con)
    assert "e=csrf" in post(site.owner, path, {k: v for k, v in data.items() if k != "csrf"}).headers["location"]
    assert "e=csrf" in post(site.owner, path, {**data, "csrf": "wrong"}).headers["location"]
    assert revisions(site.con) == 0 and audit(site.con, "feature_flag_set") == []


# --- предпросмотр и подтверждение -------------------------------------------------------------------------------

def test_preview_changes_nothing_and_counts_recent_devices(site):
    now = now_ms()
    u = add_user(site.con, "dev1", n=10)
    add_session(site.con, u, "ios", now - DAY, 1)
    add_session(site.con, u, "ios", now - 2 * DAY, 2)
    add_session(site.con, u, "windows", now - 6 * DAY, 3)
    add_session(site.con, u, "windows", now - 8 * DAY, 4)      # старше 7 дней
    add_session(site.con, u, "android", now - DAY, 5)          # платформа не выбрана
    r = post(site.owner, "preview", form(site.owner, site.con))
    assert r.status_code == 200
    assert "Заденет: 3 устройств" in r.text and "iPhone: 2" in r.text and "Windows: 1" in r.text
    assert "Android: " not in r.text.split("Заденет")[1].split("</p>")[0]
    assert "последние 7 дней" in r.text and "работает у всех" in r.text and "Подтвердить" in r.text
    assert revisions(site.con) == 0 and audit(site.con, "feature_flag_set") == []


def test_preview_shows_current_state(site):
    disable(site, platform=["android"])
    r = post(site.owner, "preview", form(site.owner, site.con))
    assert "уже выключена на Android" in r.text and "заменится" in r.text


def test_confirm_creates_revision_and_audit(site):
    before = now_ms()
    r = disable(site, reason="  сведение рвёт звук  ")
    assert "m=flag_set" in r.headers["location"]
    cur = ff.current(site.con)
    assert cur["flags"]["blend"]["platforms"] == ["ios", "windows"] and cur["reason"] == "сведение рвёт звук"
    assert before + 2 * 3_600_000 <= cur["flags"]["blend"]["until"] <= now_ms() + 2 * 3_600_000
    [row] = audit(site.con, "feature_flag_set")
    detail = json.loads(row["detail"])
    assert row["admin"] == "folzy" and row["target"] == "blend" and detail["platforms"] == ["ios", "windows"]
    assert detail["until"] == cur["flags"]["blend"]["until"] and detail["revision"] == cur["revision"]
    assert detail["reason"] == "сведение рвёт звук"
    page = site.owner.get(PAGE).text
    assert "Выключена" in page and "сведение рвёт звук" in page and "Включить обратно" in page


def test_days_unit_and_exact_maximum(site):
    assert "m=flag_set" in disable(site, amount="14", unit="d").headers["location"]
    assert "e=flag_bad_until" in disable(site, amount="15", unit="d").headers["location"]
    assert "e=flag_bad_until" in disable(site, amount="337", unit="h").headers["location"]


def test_repeated_platform_is_stored_once(site):
    assert "m=flag_set" in disable(site, platform=["windows", "ios", "windows"]).headers["location"]
    assert ff.current(site.con)["flags"]["blend"]["platforms"] == ["ios", "windows"]
    [row] = audit(site.con, "feature_flag_set")
    assert json.loads(row["detail"])["platforms"] == ["ios", "windows"]


def test_stale_expected_revision_is_refused_without_change(site):
    data = form(site.owner, site.con)
    assert "m=flag_set" in post(site.owner, "set", data).headers["location"]
    again = post(site.owner, "set", data)                      # повтор той же формы
    assert "e=flag_changed" in again.headers["location"] and revisions(site.con) == 1
    assert len(audit(site.con, "feature_flag_set")) == 1
    stale = {**data, "csrf": token(site.owner)}
    assert "e=flag_changed" in post(site.owner, "preview", stale).headers["location"]
    for path in ("clear", "rollback"):
        assert "e=flag_changed" in post(site.owner, path, {**stale, "reason": "r"}).headers["location"]
    assert revisions(site.con) == 1
    assert "Состояние изменилось" in site.owner.get(PAGE + "?e=flag_changed").text
    assert "e=flag_changed" in post(site.owner, "set", {**data, "expected": "abc"}).headers["location"]


@pytest.mark.parametrize("over,error", [
    ({"flag": "nope"}, "flag_unknown"), ({"platform": ["linux"]}, "flag_bad_platform"),
    ({"platform": None}, "flag_bad_platform"), ({"platform": ["ios", "linux"]}, "flag_bad_platform"),
    ({"platform": ["windows", "ios", ""]}, "flag_bad_platform"), ({"amount": "0"}, "flag_bad_until"),
    ({"amount": "x"}, "flag_bad_until"), ({"unit": "w"}, "flag_bad_until"),
    ({"reason": "   "}, "flag_no_reason"), ({"reason": "я" * 501}, "flag_no_reason")])
def test_invalid_input_is_refused_in_preview_and_set(site, over, error):
    for path in ("preview", "set"):
        r = post(site.owner, path, form(site.owner, site.con, **over))
        assert f"e={error}" in r.headers["location"]
    assert revisions(site.con) == 0 and audit(site.con, "feature_flag_set") == []
    assert MESSAGE[error] in site.owner.get(PAGE + f"?e={error}").text


MESSAGE = {"flag_unknown": "Такой функции нет", "flag_bad_platform": "хотя бы одну платформу",
           "flag_bad_until": "Срок вышел за допустимое", "flag_no_reason": "Причина обязательна"}


# --- включить обратно и откат -------------------------------------------------------------------------------------

def test_clear_and_rollback_with_audit(site):
    disable(site)
    assert "e=flag_no_reason" in post(site.owner, "clear", form(site.owner, site.con, reason="")).headers["location"]
    r = post(site.owner, "clear", form(site.owner, site.con, reason="починили"))
    assert "m=flag_cleared" in r.headers["location"] and ff.current(site.con)["flags"] == {}
    [clear] = audit(site.con, "feature_flag_clear")
    detail = json.loads(clear["detail"])
    assert clear["target"] == "blend" and detail["platforms"] == ["ios", "windows"] and detail["reason"] == "починили"
    assert detail["revision"] == ff.current(site.con)["revision"]
    r = post(site.owner, "rollback", form(site.owner, site.con, reason="зря включили"))
    assert "m=flag_rolled_back" in r.headers["location"]
    cur = ff.current(site.con)
    assert "blend" in cur["flags"] and cur["rollback_of"] is not None and revisions(site.con) == 3
    [rollback] = audit(site.con, "feature_flag_rollback")
    detail = json.loads(rollback["detail"])
    assert detail["rollback_of"] == cur["rollback_of"] and detail["revision"] == cur["revision"]
    assert detail["reason"] == "зря включили" and "blend" in detail["flags"]
    page = site.owner.get(PAGE).text
    assert "откат" in page and "починили" in page and "зря включили" in page


def test_rollback_needs_reason_and_history(site):
    assert "e=flag_nothing_to_rollback" in post(site.owner, "rollback", form(site.owner, site.con)).headers["location"]
    disable(site)
    assert "e=flag_no_reason" in post(site.owner, "rollback", form(site.owner, site.con, reason=" ")).headers["location"]
    assert "e=flag_unknown" in post(site.owner, "clear", form(site.owner, site.con, flag="nope", reason="r")).headers["location"]
    assert revisions(site.con) == 1 and audit(site.con, "feature_flag_rollback") == []


# --- экранирование и /config ---------------------------------------------------------------------------------------

def test_reason_is_escaped_in_page_preview_and_journal(site):
    evil = '<script>alert(1)</script>"><img src=x onerror=alert(2)>'
    preview = post(site.owner, "preview", form(site.owner, site.con, reason=evil)).text
    assert "<script>alert" not in preview and "<img src=x" not in preview and "&lt;script&gt;" in preview
    disable(site, reason=evil)
    page = site.owner.get(PAGE).text
    assert "<script>alert" not in page and "<img src=x" not in page and "&lt;script&gt;" in page
    assert "<script>alert" not in site.owner.get("/admin/audit?a=feature_flag_set").text


def test_config_carries_signed_flag_after_set(site, monkeypatch):
    key = Ed25519PrivateKey.generate()
    monkeypatch.setattr(update_keys, "decision_key", lambda: key)
    disable(site)
    body = TestClient(site.app, base_url="http://testserver").get("/api/config").json()
    payload = signing.verify_flags(body["feature_flags"], {signing.key_id(key.public_key()): key.public_key()})
    assert payload["flags"]["blend"]["platforms"] == ["ios", "windows"]
    assert payload["revision"] == ff.current(site.con)["revision"]


def test_clips_disabled_and_cleared_on_windows_only(site, monkeypatch):
    key = Ed25519PrivateKey.generate()
    monkeypatch.setattr(update_keys, "decision_key", lambda: key)
    with TestClient(site.app, base_url="http://testserver") as client:
        keys = {signing.key_id(key.public_key()): key.public_key()}

        def flag_payload():
            result = client.get("/api/config")
            assert result.status_code == 200
            return signing.verify_flags(result.json()["feature_flags"], keys)

        page = site.owner.get(PAGE).text
        assert "Клипы в плеере" in page
        assert "ссылки на клипы и настройки сохраняются" in page

        # Сведение остаётся активным флагом и не изменяется при записи клипов.
        disable(site, platform=["ios"])
        original = flag_payload()
        for other_platforms in (["ios"], ["android"], ["windows", "ios"]):
            result = disable(site, flag="clips", platform=other_platforms, reason="проверка")
            assert "e=flag_bad_platform" in result.headers["location"]
        assert flag_payload()["revision"] == original["revision"]

        result = disable(site, flag="clips", platform=["windows"], amount="1", reason="исправляем видео")
        assert "m=flag_set" in result.headers["location"]
        disabled = flag_payload()
        assert disabled["revision"] > original["revision"]
        assert disabled["flags"]["blend"] == original["flags"]["blend"]
        clips = disabled["flags"]["clips"]
        assert clips["platforms"] == ["windows"]
        assert clips["until"] > disabled["issued_at"]
        after_expiry = signing.verify_flags(ff.token(site.con, key, clips["until"]), keys)
        assert after_expiry["flags"] == original["flags"]

        [write] = [row for row in audit(site.con, "feature_flag_set") if row["target"] == "clips"]
        assert json.loads(write["detail"])["reason"] == "исправляем видео"
        result = post(site.owner, "clear", form(site.owner, site.con, flag="clips", reason="видео исправлено"))
        assert "m=flag_cleared" in result.headers["location"]
        restored = flag_payload()
        assert restored["revision"] > disabled["revision"]
        assert restored["flags"] == original["flags"]
        [clear] = audit(site.con, "feature_flag_clear")
        assert clear["target"] == "clips"
        assert json.loads(clear["detail"])["platforms"] == ["windows"]
