"""Кабинет сайта, вкладка «Поддержка» (WEB_ACCOUNT Э6): `/api/web/support/*`, `/api/support/files/*`, хранилище обращений,
перенос старой таблицы `tickets`, чистка вложений и Telegram-часть `bot/support.py` с фейковым ботом."""
import asyncio
import json
import os
import sqlite3
from types import SimpleNamespace

import pytest
from aiogram.exceptions import TelegramAPIError
from fastapi.testclient import TestClient

from sonar import bans, db, log_codes, support_store
from sonar.api import auth as api_auth
from sonar.bot import support as bot_support
from sonar.bot.support import Support
from sonar.config import Settings
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}
PASSWORD = "secret-pass"
PNG = b"\x89PNG\r\n\x1a\n" + b"0" * 64
T0 = 1_800_000_000_000
GROUP = -1003910646265


@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def settings(tmp_path):
    return Settings(data_dir=tmp_path, support_group_id=GROUP)


@pytest.fixture
def app(con, settings):
    return create_app(con, settings)


@pytest.fixture
def client(app):
    return TestClient(app, base_url="http://testserver")


def register(client, login) -> dict:
    r = client.post("/api/auth/register", json={"login": login, "password": PASSWORD, "device": PHONE})
    assert r.status_code == 200, r.text
    r = client.post("/api/web/login", json={"login": login, "password": PASSWORD}, headers=ORIGIN)
    assert r.status_code == 200, r.text
    token = r.headers["set-cookie"].split("sonar_web=", 1)[1].split(";", 1)[0]
    return {"Cookie": f"sonar_web={token}", **ORIGIN}


@pytest.fixture
def cookie(client):
    return register(client, "mira")


def uid(con, login="mira") -> str:
    return con.execute("SELECT id FROM users WHERE login = ?", (login,)).fetchone()[0]


def upload(client, cookie, name="shot.png", data=PNG, mime="image/png"):
    return client.post("/api/web/support/uploads", files={"file": (name, data, mime)}, headers=cookie)


def new_ticket(client, cookie, **over):
    body = {"kind": "support", "topic": "error", "platform": "windows", "text": "Не запускается"}
    return client.post("/api/web/support/tickets", json={**body, **over}, headers=cookie)


def add_admin_reply(con, tid, at, text="Ответ", file_kind=None):
    con.execute("INSERT INTO support_messages (ticket_id, author, text, file_kind, created_at) VALUES (?,?,?,?,?)",
                (tid, "admin", text, file_kind, at))


# ---- схема ----

OLD_SCHEMA = """
DROP TABLE support_messages; DROP TABLE tickets;
CREATE TABLE tickets (id TEXT PRIMARY KEY, user_id TEXT REFERENCES users(id), tg_id INTEGER NOT NULL, kind TEXT NOT NULL,
  platform TEXT NOT NULL, topic_id INTEGER, status TEXT NOT NULL, app_version TEXT, os TEXT, created_at INTEGER NOT NULL,
  closed_at INTEGER);
CREATE TABLE support_messages (id INTEGER PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
  author TEXT NOT NULL, text TEXT, file_id TEXT, file_kind TEXT, created_at INTEGER NOT NULL);
"""


def old_base(path):
    con = db.connect(path)
    con.executescript(OLD_SCHEMA)
    con.execute("INSERT INTO tickets (id, tg_id, kind, platform, topic_id, status, created_at) VALUES ('a1', 77, 'bug', 'ios', 5, 'open', 10)")
    con.execute("INSERT INTO tickets (id, tg_id, kind, platform, status, created_at, closed_at) VALUES ('a2', 78, 'idea', 'windows', 'closed', 11, 12)")
    con.execute("INSERT INTO support_messages (ticket_id, author, text, created_at) VALUES ('a1', 'user', 'привет', 10)")
    con.execute("INSERT INTO support_messages (ticket_id, author, text, created_at) VALUES ('a2', 'user', 'идея', 11)")
    con.close()


def test_old_tickets_table_is_rebuilt_with_data_and_cascade(tmp_path):
    path = tmp_path / "old.db"
    old_base(path)

    con = db.connect(path)

    cols = {r["name"]: r for r in con.execute("PRAGMA table_info(tickets)")}
    assert cols["tg_id"]["notnull"] == 0
    assert {"topic", "source", "log_code"} <= set(cols)
    rows = {r["id"]: r for r in con.execute("SELECT * FROM tickets")}
    assert (rows["a1"]["tg_id"], rows["a1"]["topic_id"], rows["a1"]["source"], rows["a1"]["topic"]) == (77, 5, "bot", None)
    assert (rows["a2"]["status"], rows["a2"]["closed_at"]) == ("closed", 12)
    assert con.execute("SELECT COUNT(*) FROM support_messages").fetchone()[0] == 2
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    assert con.execute("PRAGMA foreign_keys").fetchone()[0] == 1
    names = {r["name"] for r in con.execute("SELECT name FROM sqlite_master WHERE type = 'index'")}
    assert {"tickets_user", "tickets_tg", "support_files_expires"} <= names

    con.execute("INSERT INTO tickets (id, tg_id, kind, platform, status, created_at) VALUES ('w1', NULL, 'support', 'web', 'open', 20)")
    con.execute("DELETE FROM tickets WHERE id = 'a1'")
    left = [r["ticket_id"] for r in con.execute("SELECT ticket_id FROM support_messages")]
    assert left == ["a2"], "ON DELETE CASCADE пережил перестройку"


def test_migration_runs_once_and_keeps_new_rows(tmp_path):
    path = tmp_path / "old.db"
    old_base(path)
    db.connect(path).execute("UPDATE tickets SET topic = 'error', source = 'web' WHERE id = 'a1'")

    con = db.connect(path)

    assert con.execute("SELECT topic, source FROM tickets WHERE id = 'a1'").fetchone()[:] == ("error", "web")


def test_fresh_base_has_nullable_tg_id_and_new_tables(con):
    assert {r["name"]: r["notnull"] for r in con.execute("PRAGMA table_info(tickets)")}["tg_id"] == 0
    assert "files" in {r["name"] for r in con.execute("PRAGMA table_info(support_messages)")}
    assert con.execute("SELECT COUNT(*) FROM support_files").fetchone()[0] == 0


# ---- загрузка ----

def test_upload_saves_file_under_random_name(client, cookie, con, settings):
    r = upload(client, cookie, name="мой скрин.PNG")

    assert r.status_code == 201
    j = r.json()
    assert (j["name"], j["size"], j["mime"]) == ("мой скрин.PNG", len(PNG), "image/png")
    row = con.execute("SELECT * FROM support_files WHERE id = ?", (j["id"],)).fetchone()
    assert row["ticket_id"] is None and row["user_id"] == uid(con) and len(row["token"]) >= 32
    assert row["expires_at"] - row["created_at"] == support_store.FILE_TTL_MS
    assert os.path.basename(row["path"]) == f"{j['id']}.png", "на диске — id и расширение, не имя пользователя"
    assert open(row["path"], "rb").read() == PNG
    assert os.path.dirname(row["path"]) == str(settings.data_dir / "support_files")


@pytest.mark.parametrize("name, mime", [("run.exe", "application/octet-stream"), ("a.png", "text/plain"),
                                        ("a.png", "video/mp4"), ("a.svg", "image/svg+xml"), ("noext", "image/png"),
                                        ("a.exe", "")])
def test_upload_rejects_wrong_type(client, cookie, con, settings, name, mime):
    r = upload(client, cookie, name=name, mime=mime)

    assert r.status_code == 415 and r.json()["error"]["code"] == "bad_file_type"
    assert con.execute("SELECT COUNT(*) FROM support_files").fetchone()[0] == 0
    assert not (settings.data_dir / "support_files").exists() or not os.listdir(settings.data_dir / "support_files")


@pytest.mark.parametrize("name, mime", [("a.jpg", "image/jpeg"), ("a.jpeg", "image/jpeg"), ("a.webp", "image/webp"),
                                        ("a.gif", "image/gif"), ("a.heic", "image/heic"), ("a.mp4", "video/mp4"),
                                        ("a.mov", "video/quicktime"), ("a.webm", "video/webm"), ("a.m4v", "video/x-m4v")])
def test_upload_accepts_whitelisted_types(client, cookie, name, mime):
    assert upload(client, cookie, name=name, mime=mime).status_code == 201


def test_upload_over_limit_is_cut_and_leaves_nothing(client, cookie, con, settings, monkeypatch):
    monkeypatch.setattr(support_store, "MAX_FILE_BYTES", 1000)

    ok = upload(client, cookie, data=b"x" * 1000)
    big = upload(client, cookie, data=b"x" * 5000)

    assert ok.status_code == 201
    assert big.status_code == 413 and big.json()["error"]["code"] == "file_too_big"
    assert con.execute("SELECT COUNT(*) FROM support_files").fetchone()[0] == 1
    assert len(os.listdir(settings.data_dir / "support_files")) == 1, "оборванный файл стёрт с диска"


def test_upload_rejects_huge_content_length_upfront(client, cookie, monkeypatch):
    monkeypatch.setattr(support_store, "MAX_FILE_BYTES", 10)
    monkeypatch.setattr("sonar.api.web_support.BODY_OVERHEAD", 0)

    r = upload(client, cookie, data=b"x" * 3000)

    assert r.status_code == 413 and r.json()["error"]["code"] == "file_too_big"


def test_upload_garbage_content_length_is_400(client, cookie):
    r = client.post("/api/web/support/uploads", content=b"x", headers={**cookie, "content-length": "12abc"})

    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_request"


def test_upload_folder_cap(client, cookie, app, con):
    app.state.settings.support_files_max_bytes = 100

    first = upload(client, cookie, data=b"x" * 60)
    second = upload(client, cookie, data=b"x" * 60)

    assert first.status_code == 201
    assert second.status_code == 507 and second.json()["error"]["code"] == "storage_full"
    assert support_store.used_bytes(con) == 60


def test_upload_needs_session_field_and_body(client, cookie):
    assert client.post("/api/web/support/uploads", files={"file": ("a.png", PNG, "image/png")}, headers=ORIGIN).status_code == 401
    assert client.post("/api/web/support/uploads", files={"other": ("a.png", PNG, "image/png")}, headers=cookie).status_code == 400
    assert upload(client, cookie, data=b"").status_code == 400
    assert client.post("/api/web/support/uploads", json={}, headers=cookie).status_code == 400
    foreign = {"Cookie": cookie["Cookie"]}
    assert client.post("/api/web/support/uploads", files={"file": ("a.png", PNG, "image/png")}, headers=foreign).status_code == 403


def test_upload_rate_limit(client, cookie, app):
    app.state.support_limits["uploads"].limit = 2

    codes = [upload(client, cookie).status_code for _ in range(3)]

    assert codes == [201, 201, 429]


# ---- создание ----

def test_create_support_bug_idea(client, cookie, con):
    f = upload(client, cookie).json()["id"]
    r1 = new_ticket(client, cookie, files=[f])
    r2 = new_ticket(client, cookie, kind="bug", topic=None, platform="ios", text="Падает при запуске")
    r3 = new_ticket(client, cookie, kind="idea", topic="error", platform="web", text="Тёмная тема")

    assert [r.status_code for r in (r1, r2, r3)] == [201, 201, 201]
    rows = {r["kind"]: r for r in con.execute("SELECT * FROM tickets")}
    assert rows["support"]["topic"] == "error" and rows["support"]["source"] == "web" and rows["support"]["tg_id"] is None
    assert rows["bug"]["topic"] is None and rows["idea"]["topic"] is None, "тема только у «поддержки»"
    assert all(r["status"] == "open" and r["user_id"] == uid(con) for r in rows.values())
    assert con.execute("SELECT ticket_id FROM support_files WHERE id = ?", (f,)).fetchone()[0] == r1.json()["id"]
    msg = con.execute("SELECT * FROM support_messages WHERE ticket_id = ?", (r1.json()["id"],)).fetchone()
    assert (msg["author"], msg["text"], json.loads(msg["files"])) == ("user", "Не запускается", [f])


@pytest.mark.parametrize("over", [{"kind": "other"}, {"topic": None}, {"topic": "nope"}, {"platform": "linux"},
                                  {"text": "   "}, {"text": "я" * 4001}, {"files": "x"}, {"files": ["a"] * 6},
                                  {"files": [1]}, {"log_code": "SN-ZZZZZ"}])
def test_create_validation(client, cookie, con, over):
    r = new_ticket(client, cookie, **over)

    assert r.status_code == 422, r.text
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 0


def test_text_is_stripped_and_limit_is_after_strip(client, cookie, con):
    r = new_ticket(client, cookie, text="  " + "я" * 4000 + "  ")

    assert r.status_code == 201
    assert len(con.execute("SELECT text FROM support_messages").fetchone()[0]) == 4000


def test_idea_is_text_only(client, cookie, con):
    f = upload(client, cookie).json()["id"]
    code = log_codes.issue(con, uid(con), None, "windows", "1.0")

    with_file = new_ticket(client, cookie, kind="idea", files=[f])
    with_code = new_ticket(client, cookie, kind="idea", log_code=code)

    assert with_file.status_code == 422 and with_code.status_code == 422
    assert con.execute("SELECT ticket_id FROM support_files").fetchone()[0] is None


def test_files_must_be_own_and_unattached(client, cookie, con):
    other = register(client, "oleg")
    foreign = upload(client, other).json()["id"]
    mine = upload(client, cookie).json()["id"]

    assert new_ticket(client, cookie, files=[foreign]).status_code == 422
    assert new_ticket(client, cookie, files=[mine, mine]).status_code == 422
    assert new_ticket(client, cookie, files=["нет-такого"]).status_code == 422
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 0, "неудача не оставляет полусозданного обращения"
    assert new_ticket(client, cookie, files=[mine]).status_code == 201
    assert new_ticket(client, cookie, files=[mine]).status_code == 422, "прикреплённый файл второй раз не берётся"


def test_five_files_max_and_expired_file_is_refused(client, cookie, con):
    ids = [upload(client, cookie).json()["id"] for _ in range(6)]
    assert new_ticket(client, cookie, files=ids).status_code == 422
    assert new_ticket(client, cookie, files=ids[:5]).status_code == 201
    con.execute("UPDATE support_files SET expires_at = 1 WHERE id = ?", (ids[5],))
    assert new_ticket(client, cookie, files=[ids[5]]).status_code == 422


def test_log_code_known_unknown_and_expired(client, cookie, con):
    code = log_codes.issue(con, uid(con), "dev", "windows", "1.0")

    ok = new_ticket(client, cookie, kind="bug", topic=None, log_code=code.lower().replace("-", " "))
    unknown = new_ticket(client, cookie, kind="bug", topic=None, log_code="SN-AAAAA")
    con.execute("UPDATE log_codes SET created_at = 1 WHERE code = ?", (code,))
    expired = new_ticket(client, cookie, kind="bug", topic=None, log_code=code)

    assert ok.status_code == 201
    assert con.execute("SELECT log_code FROM tickets WHERE id = ?", (ok.json()["id"],)).fetchone()[0] == code
    assert unknown.status_code == 422 and unknown.json()["error"]["code"] == "log_code_unknown"
    assert expired.status_code == 422 and expired.json()["error"]["code"] == "log_code_unknown"


def test_foreign_log_code_is_refused_like_unknown(client, cookie, con):
    other = register(client, "oleg")
    theirs = log_codes.issue(con, uid(con, "oleg"), None, "windows", "1.0")
    anonymous = log_codes.issue(con, None, "dev", "windows", "1.0")

    foreign = new_ticket(client, cookie, kind="bug", topic=None, log_code=theirs)
    nobody = new_ticket(client, cookie, kind="bug", topic=None, log_code=anonymous)
    unknown = new_ticket(client, cookie, kind="bug", topic=None, log_code="SN-AAAAA")
    owner = new_ticket(client, other, kind="bug", topic=None, log_code=theirs)

    assert foreign.status_code == nobody.status_code == unknown.status_code == 422
    assert foreign.json() == unknown.json(), "чужой код неотличим от неизвестного"
    assert owner.status_code == 201
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 1


def test_tg_id_comes_from_linked_telegram(client, cookie, app, con):
    app.state.accounts.link_tg(app.state.accounts.by_id(uid(con)), 555, "mira_tg")

    r = new_ticket(client, cookie)

    assert con.execute("SELECT tg_id FROM tickets WHERE id = ?", (r.json()["id"],)).fetchone()[0] == 555


def test_blocked_telegram_cannot_write(client, cookie, app, con):
    app.state.accounts.link_tg(app.state.accounts.by_id(uid(con)), 555, None)
    bans.report_block(con, "admin", 555, "спам")

    r = new_ticket(client, cookie)

    assert r.status_code == 403 and r.json()["error"]["code"] == "support_blocked"
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 0


def test_account_without_telegram_is_not_blocked(client, cookie):
    assert new_ticket(client, cookie).status_code == 201


def test_block_survives_unlinking_telegram(client, cookie, con):
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('old', ?, 555, 'bug', 'ios', 'closed', 1)",
                (uid(con),))
    bans.report_block(con, "admin", 555, "спам")

    r = new_ticket(client, cookie)

    assert r.status_code == 403 and r.json()["error"]["code"] == "support_blocked"
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 1


def test_block_of_other_accounts_telegram_does_not_touch_me(client, cookie, con):
    other = register(client, "oleg")
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('old', ?, 555, 'bug', 'ios', 'closed', 1)",
                (uid(con, "oleg"),))
    bans.report_block(con, "admin", 555, "спам")

    assert new_ticket(client, cookie).status_code == 201
    assert new_ticket(client, other).status_code == 403


def test_ticket_rate_limit_and_csrf_and_session(client, cookie, app):
    assert client.post("/api/web/support/tickets", json={}, headers={"Cookie": cookie["Cookie"]}).status_code == 403
    assert client.post("/api/web/support/tickets", json={}, headers=ORIGIN).status_code == 401
    app.state.support_limits["tickets"].limit = 1

    assert new_ticket(client, cookie).status_code == 201
    assert new_ticket(client, cookie).status_code == 429


# ---- список, карточка, сообщения ----

def test_list_statuses_preview_and_pagination(client, cookie, con):
    a = new_ticket(client, cookie, text="первый\n\nтекст").json()["id"]
    b = new_ticket(client, cookie, text="второй").json()["id"]
    c = new_ticket(client, cookie, text="третий " + "я" * 200).json()["id"]
    for tid, at in ((a, T0), (b, T0 + 10), (c, T0 + 20)):
        con.execute("UPDATE tickets SET created_at = ? WHERE id = ?", (at, tid))
        con.execute("UPDATE support_messages SET created_at = ? WHERE ticket_id = ?", (at, tid))
    add_admin_reply(con, b, T0 + 100)
    add_admin_reply(con, a, T0 + 50)
    con.execute("INSERT INTO support_messages (ticket_id, author, text, created_at) VALUES (?, 'user', 'ещё', ?)", (a, T0 + 60))
    con.execute("UPDATE tickets SET status = 'closed' WHERE id = ?", (c,))

    r = client.get("/api/web/support/tickets", headers=cookie)

    items = {i["id"]: i for i in r.json()["items"]}
    assert [i["id"] for i in r.json()["items"]] == [c, b, a]
    assert (items[a]["status"], items[b]["status"], items[c]["status"]) == ("waiting", "answered", "closed")
    assert items[a]["preview"] == "первый текст" and len(items[c]["preview"]) == 120
    assert items[b]["updated_at"] == T0 + 100 and items[b]["created_at"] == T0 + 10
    assert items[a]["topic"] == "error" and items[a]["platform"] == "windows" and items[a]["kind"] == "support"

    p1 = client.get("/api/web/support/tickets", params={"limit": 2}, headers=cookie).json()
    p2 = client.get("/api/web/support/tickets", params={"limit": 2, "before": p1["next_before"]}, headers=cookie).json()
    assert [i["id"] for i in p1["items"]] == [c, b] and p1["next_before"]
    assert [i["id"] for i in p2["items"]] == [a] and p2["next_before"] is None
    assert client.get("/api/web/support/tickets", params={"limit": 0}, headers=cookie).status_code == 400


def test_list_shows_bot_tickets_by_user_and_by_linked_telegram(client, cookie, app, con):
    me = uid(con)
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('by_user', ?, 9, 'bug', 'ios', 'open', 1)", (me,))
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('by_tg', NULL, 555, 'idea', 'ios', 'open', 2)")
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('alien', NULL, 556, 'idea', 'ios', 'open', 3)")

    before = [i["id"] for i in client.get("/api/web/support/tickets", headers=cookie).json()["items"]]
    app.state.accounts.link_tg(app.state.accounts.by_id(me), 555, None)
    after = [i["id"] for i in client.get("/api/web/support/tickets", headers=cookie).json()["items"]]

    assert before == ["by_user"] and after == ["by_tg", "by_user"]
    assert client.get("/api/web/support/tickets/by_tg", headers=cookie).status_code == 200


def test_card_has_messages_files_and_telegram_attachment_kind(client, cookie, con):
    f = upload(client, cookie, name="a.mp4", mime="video/mp4", data=b"v" * 10).json()
    tid = new_ticket(client, cookie, files=[f["id"]]).json()["id"]
    add_admin_reply(con, tid, support_store.now_ms() + 5, text="Смотрим", file_kind="photo")
    code = log_codes.issue(con, uid(con), None, "windows", "1")
    con.execute("UPDATE tickets SET log_code = ? WHERE id = ?", (code, tid))

    r = client.get(f"/api/web/support/tickets/{tid}", headers=cookie)

    j = r.json()
    assert r.status_code == 200 and j["id"] == tid and j["log_code"] == code and j["status"] == "answered"
    first, second = j["messages"]
    assert first["author"] == "user" and first["text"] == "Не запускается"
    assert first["files"] == [{"id": f["id"], "name": "a.mp4", "size": 10, "mime": "video/mp4"}] and first["file_kind"] is None
    assert second["author"] == "admin" and second["files"] == [] and second["file_kind"] == "photo"


def test_foreign_ticket_is_404(client, cookie, con):
    tid = new_ticket(client, cookie).json()["id"]
    other = register(client, "oleg")

    assert client.get(f"/api/web/support/tickets/{tid}", headers=other).status_code == 404
    assert client.get(f"/api/web/support/tickets/{tid}", headers=other).json()["error"]["code"] == "not_found"
    assert client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": "эй"}, headers=other).status_code == 404
    assert client.get("/api/web/support/tickets/нет", headers=cookie).status_code == 404
    assert con.execute("SELECT COUNT(*) FROM support_messages").fetchone()[0] == 1


def test_post_message_and_closed_ticket(client, cookie, con):
    tid = new_ticket(client, cookie).json()["id"]
    f = upload(client, cookie).json()["id"]

    r = client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": " ещё раз ", "files": [f]}, headers=cookie)

    assert r.status_code == 201
    last = con.execute("SELECT * FROM support_messages WHERE ticket_id = ? ORDER BY id DESC", (tid,)).fetchone()
    assert (last["author"], last["text"], json.loads(last["files"])) == ("user", "ещё раз", [f])
    assert client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": " "}, headers=cookie).status_code == 422
    con.execute("UPDATE tickets SET status = 'closed' WHERE id = ?", (tid,))
    closed = client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": "а?"}, headers=cookie)
    assert closed.status_code == 409 and closed.json()["error"]["code"] == "ticket_closed"


def test_messages_rate_limit(client, cookie, app):
    tid = new_ticket(client, cookie).json()["id"]
    app.state.support_limits["messages"].limit = 1

    codes = [client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": "x"}, headers=cookie).status_code for _ in range(2)]

    assert codes == [201, 429]


# ---- отдача файлов ----

def attach(client, cookie, **kw):
    f = upload(client, cookie, **kw).json()
    new_ticket(client, cookie, files=[f["id"]])
    return f


def test_link_works_without_session_with_safe_headers(client, cookie, con):
    f = attach(client, cookie, name="отчёт.mov", mime="video/quicktime", data=b"movie")
    token = con.execute("SELECT token FROM support_files WHERE id = ?", (f["id"],)).fetchone()[0]

    r = client.get(f"/api/support/files/{token}")

    assert r.status_code == 200 and r.content == b"movie"
    assert r.headers["content-type"] == "video/quicktime"
    assert r.headers["x-content-type-options"] == "nosniff"
    assert r.headers["content-disposition"].startswith("attachment;") and "%D0%BE%D1%82%D1%87%D1%91%D1%82.mov" in r.headers["content-disposition"]


def test_link_unknown_or_expired_is_404(client, cookie, con):
    f = attach(client, cookie)
    token = con.execute("SELECT token FROM support_files WHERE id = ?", (f["id"],)).fetchone()[0]
    assert client.get("/api/support/files/nope").status_code == 404
    assert client.get(f"/api/support/files/{f['id']}").status_code == 404, "id — не секрет, по нему не отдаём"
    con.execute("UPDATE support_files SET expires_at = 1")

    assert client.get(f"/api/support/files/{token}").status_code == 404


def test_link_404_when_file_vanished_from_disk(client, cookie, con):
    f = attach(client, cookie)
    row = con.execute("SELECT * FROM support_files WHERE id = ?", (f["id"],)).fetchone()
    os.unlink(row["path"])

    assert client.get(f"/api/support/files/{row['token']}").status_code == 404


def test_own_file_with_session_only_for_author(client, cookie):
    f = attach(client, cookie)
    other = register(client, "oleg")

    mine = client.get(f"/api/web/support/files/{f['id']}", headers=cookie)

    assert mine.status_code == 200 and mine.content == PNG
    assert mine.headers["x-content-type-options"] == "nosniff" and mine.headers["content-disposition"].startswith("attachment;")
    assert client.get(f"/api/web/support/files/{f['id']}", headers=other).status_code == 404
    assert client.get(f"/api/web/support/files/{f['id']}").status_code == 401


# ---- чистка и удаление аккаунта ----

def test_prune_removes_old_orphans_and_expired_but_keeps_fresh(client, cookie, con):
    kept = attach(client, cookie)["id"]
    orphan_new = upload(client, cookie).json()["id"]
    orphan_old = upload(client, cookie).json()["id"]
    expired = attach(client, cookie)["id"]
    now = support_store.now_ms()
    con.execute("UPDATE support_files SET created_at = ? WHERE id = ?", (now - support_store.ORPHAN_TTL_MS - 1, orphan_old))
    con.execute("UPDATE support_files SET expires_at = ? WHERE id = ?", (now - 1, expired))
    paths = {r["id"]: r["path"] for r in con.execute("SELECT id, path FROM support_files")}

    removed = support_store.prune(con, now)

    left = {r["id"] for r in con.execute("SELECT id FROM support_files")}
    assert removed == 2 and left == {kept, orphan_new}
    assert os.path.exists(paths[kept]) and os.path.exists(paths[orphan_new])
    assert not os.path.exists(paths[orphan_old]) and not os.path.exists(paths[expired])


def test_prune_by_age_even_if_attached_after_30_days(client, cookie, con):
    f = attach(client, cookie)["id"]
    path = con.execute("SELECT path FROM support_files WHERE id = ?", (f,)).fetchone()[0]

    support_store.prune(con, support_store.now_ms() + support_store.FILE_TTL_MS + 1000)

    assert con.execute("SELECT COUNT(*) FROM support_files").fetchone()[0] == 0 and not os.path.exists(path)


def test_deleting_account_removes_its_files(client, cookie, app, con):
    attach(client, cookie)
    upload(client, cookie)
    other = register(client, "oleg")
    keep = attach(client, other)["id"]
    paths = [r["path"] for r in con.execute("SELECT path FROM support_files WHERE user_id = ?", (uid(con),))]
    assert len(paths) == 2 and all(os.path.exists(p) for p in paths)

    app.state.accounts.delete(app.state.accounts.by_id(uid(con)))

    assert not any(os.path.exists(p) for p in paths)
    assert [r["id"] for r in con.execute("SELECT id FROM support_files")] == [keep]
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 1, "обращение с сайта без Telegram стёрто"


@pytest.mark.parametrize("mime", ["", "application/octet-stream"])
def test_upload_without_type_takes_type_from_extension(client, cookie, con, mime):
    r = upload(client, cookie, name="IMG_1.heic", mime=mime)

    assert r.status_code == 201 and r.json()["mime"] == "image/heic"


# ---- Telegram ----

class FakeBot:
    """Записывает вызовы; `fail` — имена методов, которые падают ошибкой Telegram."""

    def __init__(self, fail=()):
        self.calls, self.fail, self._id = [], set(fail), 100

    def __getattr__(self, name):
        async def call(*args, **kw):
            if name == "send_message" and args:
                kw = {"chat_id": args[0], "text": args[1], **kw}      # бот зовёт его позиционно
            self.calls.append((name, args, kw))
            if name in self.fail:
                raise TelegramAPIError(method=None, message="сбой")
            self._id += 1
            return SimpleNamespace(message_id=self._id, message_thread_id=self._id)
        return call

    def named(self, name):
        return [kw for n, _, kw in self.calls if n == name]


@pytest.fixture
def tg(app, con, settings):
    bot = FakeBot()
    app.state.support = Support(bot, con, settings)
    return bot


def test_web_ticket_goes_to_forum_topic_with_card(client, cookie, tg, con, settings):
    f = upload(client, cookie, name="shot.png").json()
    code = log_codes.issue(con, uid(con), None, "windows", "1.0")
    log_codes.attach_message(con, code, -1002276939424, 42)

    r = new_ticket(client, cookie, platform="ios", topic="payment", text="Деньги ушли", files=[f["id"]], log_code=code)

    tid = r.json()["id"]
    topic = tg.named("create_forum_topic")[0]
    assert topic["name"] == f"#{tid} · Поддержка · Оплата · iOS — @mira"
    thread = con.execute("SELECT topic_id FROM tickets WHERE id = ?", (tid,)).fetchone()[0]
    assert thread is not None
    card, text = tg.named("send_message")
    assert card["message_thread_id"] == thread and card["chat_id"] == settings.support_group_id
    assert "@mira" in card["text"] and "Telegram: не привязан" in card["text"] and "с сайта" in card["text"]
    assert f'<a href="https://t.me/c/2276939424/42">' in card["text"] and code in card["text"]
    assert text["text"] == "Деньги ушли" and text["message_thread_id"] == thread
    photo = tg.named("send_photo")[0]
    assert photo["message_thread_id"] == thread and photo["caption"] == "shot.png"


def test_card_shows_telegram_id_and_bare_code_without_message(client, cookie, tg, app, con):
    app.state.accounts.link_tg(app.state.accounts.by_id(uid(con)), 555, None)
    code = log_codes.issue(con, uid(con), None, "windows", "1.0")

    new_ticket(client, cookie, kind="bug", topic=None, log_code=code)

    card = tg.named("send_message")[0]["text"]
    assert "555" in card and "не привязан" not in card
    assert code in card and "<a href" not in card.split("Код журнала")[1]


def test_big_file_goes_as_link_and_video_as_video(client, cookie, tg, con, settings, monkeypatch):
    monkeypatch.setattr(bot_support, "TELEGRAM_FILE_MAX", 100)
    big = upload(client, cookie, name="big.mp4", mime="video/mp4", data=b"v" * 500).json()
    small = upload(client, cookie, name="small.mp4", mime="video/mp4", data=b"v" * 50).json()
    token = con.execute("SELECT token FROM support_files WHERE id = ?", (big["id"],)).fetchone()[0]

    new_ticket(client, cookie, files=[big["id"], small["id"]])

    lines = [kw["text"] for kw in tg.named("send_message")]
    assert f"Файл big.mp4, 1 МБ: {settings.site_url}/api/support/files/{token} (30 дней)" in lines
    assert [kw["caption"] for kw in tg.named("send_video")] == ["small.mp4"]


def test_file_rejected_by_telegram_falls_back_to_link(client, cookie, app, con, settings):
    bot = FakeBot(fail=("send_photo",))
    app.state.support = Support(bot, con, settings)
    f = upload(client, cookie).json()
    token = con.execute("SELECT token FROM support_files WHERE id = ?", (f["id"],)).fetchone()[0]

    r = new_ticket(client, cookie, files=[f["id"]])

    assert r.status_code == 201
    assert any(token in kw["text"] for kw in bot.named("send_message"))


def test_telegram_failure_does_not_break_api(client, cookie, app, con, settings):
    app.state.support = Support(FakeBot(fail=("create_forum_topic",)), con, settings)

    r = new_ticket(client, cookie)

    assert r.status_code == 201
    assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 1
    assert con.execute("SELECT COUNT(*) FROM support_messages").fetchone()[0] == 1


def asgi_post(app, path, headers, payload):
    """Дёргаем приложение «руками» и пишем порядок событий: TestClient дожидается и фоновых задач, по нему не видно,
    ушёл ли ответ раньше отправки в Telegram."""
    events, body = [], json.dumps(payload).encode()
    raw = [(k.lower().encode(), v.encode()) for k, v in {**headers, "Content-Type": "application/json",
                                                          "Content-Length": str(len(body)), "Host": "testserver"}.items()]
    scope = {"type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1", "method": "POST", "scheme": "http", "path": path,
             "raw_path": path.encode(), "query_string": b"", "headers": raw, "client": ("127.0.0.1", 1), "server": ("testserver", 80)}
    sent = []

    async def receive():
        return {"type": "http.request", "body": body, "more_body": False}

    async def send(message):
        sent.append(message)
        if message["type"] == "http.response.body" and not message.get("more_body"):
            events.append("response_sent")

    return scope, receive, send, events, sent


class SlowSupport:
    """Отправка в Telegram, которая тянется: пишет в `events` начало и конец."""

    def __init__(self, events):
        self.events = events

    async def create_web(self, *args):
        self.events.append("telegram_start")
        await asyncio.sleep(0.2)
        self.events.append("telegram_done")

    async def post_web(self, *args):
        await self.create_web()


@pytest.mark.parametrize("path_of, payload, status", [
    (lambda tid: "/api/web/support/tickets", {"kind": "support", "topic": "error", "platform": "web", "text": "Не работает"}, 201),
    (lambda tid: f"/api/web/support/tickets/{tid}/messages", {"text": "Добавка"}, 201),
])
def test_response_does_not_wait_for_telegram(app, client, cookie, path_of, payload, status):
    tid = new_ticket(client, cookie).json()["id"]
    scope, receive, send, events, sent = asgi_post(app, path_of(tid), cookie, payload)
    app.state.support = SlowSupport(events)

    asyncio.run(app(scope, receive, send))

    assert sent[0]["status"] == status
    assert events == ["response_sent", "telegram_start", "telegram_done"], "ответ ушёл раньше, чем Telegram доделал"


def test_background_telegram_error_goes_to_log_not_to_client(client, cookie, app, caplog):
    class Broken:
        async def create_web(self, *args):
            raise RuntimeError("сеть упала")

    app.state.support = Broken()

    with caplog.at_level("ERROR", logger="sonar.support"):
        r = new_ticket(client, cookie)

    assert r.status_code == 201
    assert any("не дошло до Telegram" in rec.message and rec.exc_info for rec in caplog.records)


def test_topic_failure_sends_card_to_general_chat_with_ticket_number(client, cookie, app, con, settings):
    bot = FakeBot(fail=("create_forum_topic",))
    app.state.support = Support(bot, con, settings)

    tid = new_ticket(client, cookie).json()["id"]

    card, text = bot.named("send_message")
    assert card["chat_id"] == settings.support_group_id and card["message_thread_id"] is None
    assert f"#{tid}" in card["text"] and "реплаем" in card["text"]
    assert text["text"] == f"#{tid}\nНе запускается" and text["message_thread_id"] is None
    assert con.execute("SELECT topic_id FROM tickets WHERE id = ?", (tid,)).fetchone()[0] is None
    assert con.execute("SELECT COUNT(*) FROM kv WHERE key LIKE ?", (f"relay:{settings.support_group_id}:%",)).fetchone()[0] == 2


def test_owner_reply_in_general_chat_finds_ticket_after_topic_failure(client, cookie, app, con, settings):
    bot = FakeBot(fail=("create_forum_topic",))
    sup = app.state.support = Support(bot, con, settings)
    tid = new_ticket(client, cookie).json()["id"]
    card_id = int(con.execute("SELECT key FROM kv WHERE key LIKE 'relay:%' ORDER BY key LIMIT 1").fetchone()[0].rsplit(":", 1)[1])
    reply = SimpleNamespace(chat=SimpleNamespace(id=GROUP), message_thread_id=None, reply_to_message=SimpleNamespace(message_id=card_id))
    stray = SimpleNamespace(chat=SimpleNamespace(id=GROUP), message_thread_id=None, reply_to_message=SimpleNamespace(message_id=1))

    assert sup.ticket_for_staff_message(reply)["id"] == tid
    assert sup.ticket_for_staff_message(stray) is None


def test_message_retries_topic_creation_when_ticket_has_none(client, cookie, app, con, settings):
    app.state.support = Support(FakeBot(fail=("create_forum_topic",)), con, settings)
    tid = new_ticket(client, cookie).json()["id"]
    bot = FakeBot()
    app.state.support = Support(bot, con, settings)

    client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": "Добавка"}, headers=cookie)

    thread = con.execute("SELECT topic_id FROM tickets WHERE id = ?", (tid,)).fetchone()[0]
    assert thread is not None and len(bot.named("create_forum_topic")) == 1
    card, text = bot.named("send_message")
    assert f"#{tid}" in card["text"] and card["message_thread_id"] == thread
    assert text["text"] == "Добавка" and text["message_thread_id"] == thread


def test_message_goes_to_same_topic(client, cookie, tg, con):
    tid = new_ticket(client, cookie).json()["id"]
    thread = con.execute("SELECT topic_id FROM tickets WHERE id = ?", (tid,)).fetchone()[0]
    tg.calls.clear()

    client.post(f"/api/web/support/tickets/{tid}/messages", json={"text": "Добавка"}, headers=cookie)

    sent = tg.named("send_message")
    assert len(sent) == 1 and sent[0]["text"] == "Добавка" and sent[0]["message_thread_id"] == thread


def test_without_forum_group_text_carries_ticket_number(client, cookie, app, con, settings):
    settings.support_group_id = None
    settings.owner_tg_id = 1
    bot = FakeBot()
    app.state.support = Support(bot, con, settings)

    tid = new_ticket(client, cookie).json()["id"]

    assert bot.named("create_forum_topic") == []
    assert bot.named("send_message")[1]["text"] == f"#{tid}\nНе запускается"
    assert con.execute("SELECT COUNT(*) FROM kv WHERE key LIKE 'relay:1:%'").fetchone()[0] == 2


def test_no_bot_means_database_only(client, cookie, app, con):
    assert getattr(app.state, "support", None) is None

    assert new_ticket(client, cookie).status_code == 201


def web_ticket(con, tg_id=None, topic_id=7):
    con.execute("INSERT INTO tickets (id, tg_id, kind, platform, topic_id, status, created_at, source) VALUES ('w1', ?, 'support', 'web', ?, 'open', 1, 'web')",
                (tg_id, topic_id))
    return con.execute("SELECT * FROM tickets WHERE id = 'w1'").fetchone()


def owner_message(text="Ответ владельца"):
    return SimpleNamespace(text=text, caption=None, photo=None, chat=SimpleNamespace(id=GROUP), message_id=9, message_thread_id=7)


def test_owner_reply_without_tg_id_is_not_sent_to_telegram(con, settings):
    bot = FakeBot()
    sup = Support(bot, con, settings)
    t = web_ticket(con)

    asyncio.run(sup.reply(t, owner_message()))

    assert bot.calls == []
    row = con.execute("SELECT author, text FROM support_messages WHERE ticket_id = 'w1'").fetchone()
    assert (row["author"], row["text"]) == ("admin", "Ответ владельца")


def test_owner_reply_with_tg_id_is_sent_and_saved(con, settings):
    bot = FakeBot()
    sup = Support(bot, con, settings)
    t = web_ticket(con, tg_id=555)

    asyncio.run(sup.reply(t, owner_message()))

    assert [(n, kw["chat_id"]) for n, _, kw in bot.calls] == [("send_message", 555)]
    assert con.execute("SELECT COUNT(*) FROM support_messages WHERE author = 'admin'").fetchone()[0] == 1


def test_owner_reply_survives_telegram_refusal(con, settings):
    sup = Support(FakeBot(fail=["send_message"]), con, settings)
    t = web_ticket(con, tg_id=555)

    result = asyncio.run(sup.reply(t, owner_message()))

    assert result == bot_support.REPLY_FAILED
    row = con.execute("SELECT author, text FROM support_messages WHERE ticket_id = 'w1'").fetchone()
    assert (row["author"], row["text"]) == ("admin", "Ответ владельца"), "ответ виден на сайте, хоть Telegram и отказал"


def test_owner_reply_result_tells_where_it_went(con, settings):
    sup = Support(FakeBot(), con, settings)

    assert asyncio.run(sup.reply(web_ticket(con, tg_id=555), owner_message())) == bot_support.REPLY_SENT
    con.execute("UPDATE tickets SET tg_id = NULL")
    assert asyncio.run(sup.reply(con.execute("SELECT * FROM tickets").fetchone(), owner_message())) == bot_support.REPLY_SITE_ONLY


def test_owner_file_reply_keeps_telegram_file_id(con, settings):
    sup = Support(FakeBot(), con, settings)
    t = web_ticket(con)
    msg = SimpleNamespace(text=None, caption="вот", photo=[SimpleNamespace(file_id="AgAD")], chat=SimpleNamespace(id=GROUP), message_id=9)

    asyncio.run(sup.reply(t, msg))

    row = con.execute("SELECT text, file_id, file_kind FROM support_messages").fetchone()
    assert (row["text"], row["file_id"], row["file_kind"]) == ("вот", "AgAD", "photo")


def test_verdict_and_close_without_tg_id_skip_the_user_message(con, settings):
    bot = FakeBot()
    sup = Support(bot, con, settings)
    web_ticket(con)
    con.execute("UPDATE tickets SET kind = 'idea' WHERE id = 'w1'")

    assert asyncio.run(sup.verdict("w1", True)) == bot_support.REPLY_SITE_ONLY
    assert asyncio.run(sup.verdict("w1", False)) == "already"
    assert con.execute("SELECT status FROM tickets WHERE id = 'w1'").fetchone()[0] == "open"
    assert [row["text"] for row in con.execute("SELECT text FROM support_messages")] == ["Твоя идея #w1 принята."]
    asyncio.run(sup.close("w1", notify_user=True))

    assert all(kw.get("chat_id") != 555 and kw.get("chat_id") is not None for kw in bot.named("send_message"))
    assert [kw["chat_id"] for kw in bot.named("send_message")] == [GROUP], "только пометка в теме, человеку в Telegram — ничего"
    assert con.execute("SELECT status FROM tickets WHERE id = 'w1'").fetchone()[0] == "closed"


def test_bot_writes_to_newest_open_ticket(con, settings):
    sup = Support(FakeBot(), con, settings)
    for tid, at in (("old", 1), ("new", 5), ("mid", 3)):
        con.execute("INSERT INTO tickets (id, tg_id, kind, platform, status, created_at) VALUES (?, 7, 'bug', 'ios', 'open', ?)", (tid, at))
    con.execute("INSERT INTO tickets (id, tg_id, kind, platform, status, created_at) VALUES ('shut', 7, 'bug', 'ios', 'closed', 9)")

    assert sup.open_ticket(7)["id"] == "new"
    assert sup.open_ticket(8) is None


def test_bot_create_still_works_with_new_schema(con, settings):
    bot = FakeBot()
    sup = Support(bot, con, settings)
    tg = SimpleNamespace(id=7, full_name="Мира", username="mira")
    msg = SimpleNamespace(from_user=tg, text="не работает", caption=None, photo=None, chat=SimpleNamespace(id=7), message_id=1)

    tid = asyncio.run(sup.create(None, msg, "bug", "ios"))

    row = con.execute("SELECT * FROM tickets WHERE id = ?", (tid,)).fetchone()
    assert (row["tg_id"], row["source"], row["topic"]) == (7, "bot", None)


@pytest.mark.parametrize("count", [499, 500, 501])
def test_ticket_card_starts_with_newest_page_and_preserves_equal_timestamps(client, cookie, con, count):
    tid = new_ticket(client, cookie).json()["id"]
    con.execute("UPDATE support_messages SET created_at = ?, text = '0' WHERE ticket_id = ?", (T0, tid))
    con.executemany(
        "INSERT INTO support_messages (ticket_id, author, text, created_at, file_kind) VALUES (?, 'admin', ?, ?, ?)",
        [(tid, str(i), T0, "photo" if i == count - 1 else None) for i in range(1, count)],
    )
    route = f"/api/web/support/tickets/{tid}"
    head = client.get(route, headers=cookie).json()
    assert len(head["messages"]) == min(count, 500)
    assert head["messages"][-1]["text"] == str(count - 1)
    assert head["messages"][-1]["file_kind"] == "photo"
    assert head["messages"][-1]["id"] == head["last_message_id"]
    cursor = head["next_before"]
    if count > 500:
        assert cursor
        tail = client.get(route, headers=cookie, params={"before": cursor}).json()
        assert [m["text"] for m in tail["messages"]] == ["0"]
        assert tail["next_before"] is None
        assert head["messages"][0]["text"] == "1"
    else:
        assert cursor is None


@pytest.mark.parametrize("accepted", [False, True])
@pytest.mark.parametrize("delivery", ["site_only", "sent", "failed"])
def test_verdict_is_recorded_once_even_when_telegram_fails(con, settings, accepted, delivery):
    from aiogram.exceptions import TelegramBadRequest
    from aiogram.methods import SendMessage

    class VerdictBot(FakeBot):
        async def send_message(self, chat_id, text, **kwargs):
            assert con.execute("SELECT COUNT(*) FROM support_messages WHERE ticket_id = 'w1'").fetchone()[0] == 1
            if delivery == "failed":
                raise TelegramBadRequest(SendMessage(chat_id=chat_id, text=text), "blocked")
            return await super().__getattr__("send_message")(chat_id, text, **kwargs)

    bot = VerdictBot()
    sup = Support(bot, con, settings)
    web_ticket(con, tg_id=None if delivery == "site_only" else 555)
    con.execute("UPDATE tickets SET kind = 'idea' WHERE id = 'w1'")
    assert asyncio.run(sup.verdict("w1", accepted)) == delivery
    assert asyncio.run(sup.verdict("w1", accepted)) == "already"
    assert len(bot.named("send_message")) == int(delivery == "sent")
    rows = con.execute("SELECT author, text FROM support_messages").fetchall()
    assert [tuple(row) for row in rows] == [("admin", f"Твоя идея #w1 {'принята' if accepted else 'отклонена'}.")]
    assert con.execute("SELECT status FROM tickets WHERE id = 'w1'").fetchone()[0] == "open"


def test_migration_interrupted_after_drop_can_restart_or_restore(tmp_path):
    from contextlib import closing

    base = tmp_path / "original.db"
    old_base(base)

    def copy(source, target):
        with closing(sqlite3.connect(source)) as src, closing(sqlite3.connect(target)) as dst:
            src.backup(dst)

    working, reserve = tmp_path / "working.db", tmp_path / "reserve.db"
    copy(base, working)
    copy(working, reserve)
    reached = []
    with closing(sqlite3.connect(working, isolation_level=None)) as con:
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA foreign_keys = ON")

        def interrupt(action, first, second, *_):
            if action == sqlite3.SQLITE_ALTER_TABLE and second == "new_tickets":
                reached.append(second)
                return sqlite3.SQLITE_DENY
            return sqlite3.SQLITE_OK

        con.set_authorizer(interrupt)
        with pytest.raises(sqlite3.DatabaseError):
            db._migrate(con)
        con.set_authorizer(None)
        assert reached == ["new_tickets"]
        assert not con.in_transaction
        assert con.execute("PRAGMA foreign_keys").fetchone()[0] == 1
        assert con.execute("SELECT COUNT(*) FROM tickets").fetchone()[0] == 2
        assert not con.execute("SELECT 1 FROM sqlite_master WHERE name='new_tickets'").fetchone()
    restored = tmp_path / "restored.db"
    copy(reserve, restored)
    for path in (working, working, restored):
        with closing(db.connect(path)) as con:
            assert con.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
            assert not con.execute("PRAGMA foreign_key_check").fetchall()
            assert con.execute("SELECT COUNT(*) FROM tickets JOIN support_messages ON tickets.id=ticket_id").fetchone()[0] == 2
            indexes = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='index'")}
            assert {i[0] for i in db.SUPPORT_INDEXES} <= indexes
    with closing(sqlite3.connect(base)) as con:
        assert dict((r[1], r[3]) for r in con.execute("PRAGMA table_info(tickets)"))["tg_id"] == 1
