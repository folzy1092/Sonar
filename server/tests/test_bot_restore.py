"""Бот: /restore_likes — распаковка бэкапа, превью, применение, кнопки и «чужим — молчание»."""
import asyncio
import json
import shutil
import sqlite3
import zipfile
from pathlib import Path
from types import SimpleNamespace

import pytest

from sonar import sync
from sonar.bot import restore as R
from sonar.db import now_ms

OWNER, STRANGER = 100, 200
UID = "u_1"


class FakeShower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append((chat_id, screen))

    async def edit(self, msg, screen):
        self.shown.append((None, screen))


def like_value(i):
    return {"kind": "track", "added_at": 1, "track": {"ref": f"sc:{i}", "title": f"t{i}"}}


def live_likes(con):
    return {r["key"] for r in con.execute("SELECT key FROM sync_rows WHERE user_id = ? AND type = 'like'"
                                          " AND value_json IS NOT NULL", (UID,))}


@pytest.fixture
def live(con, tmp_path):
    """Живая база: 10 лайков, из них 7 потом «стёрты». Копия до стирания — в tmp_path/'sonar.db'."""
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (UID, 1, "folzy", "Folzy", "Folzy", now_ms()))
    sync.push(con, UID, [sync.Op(f"add:{i}", "like", f"sc:{i}", like_value(i), 1) for i in range(10)])
    copy = tmp_path / "sonar.db"
    dst = sqlite3.connect(copy)
    con.backup(dst)
    dst.close()
    sync.push(con, UID, [sync.Op(f"del:{i}", "like", f"sc:{i}", None, 2) for i in range(7)])
    return con


@pytest.fixture
def backup_db(live, tmp_path):
    return tmp_path / "sonar.db"


def make_zip(path, members):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as zf:
        for name, data in members.items():
            zf.writestr(name, data)
    return path


@pytest.fixture(autouse=True)
def clean_pending():
    R._pending.clear()
    yield
    for t in list(R._pending):
        R._drop(t)


# ---- extract_db ----

def test_extract_db_from_zip(backup_db, tmp_path):
    z = tmp_path / "b.zip"
    with zipfile.ZipFile(z, "w") as zf:
        zf.write(backup_db, "sonar.db")
    dest = tmp_path / "out"
    dest.mkdir()
    out = R.extract_db(z, dest)
    assert out == dest / "sonar.db" and out.read_bytes() == backup_db.read_bytes()


def test_extract_db_without_member_fails(tmp_path):
    z = make_zip(tmp_path / "b.zip", {"other.db": b"x"})
    with pytest.raises(R.RestoreError, match="нет файла sonar.db"):
        R.extract_db(z, tmp_path)


def test_extract_db_ignores_path_members(tmp_path):
    z = make_zip(tmp_path / "b.zip", {"../x/sonar.db": b"evil", "dir/sonar.db": b"evil"})
    dest = tmp_path / "out"
    dest.mkdir()
    with pytest.raises(R.RestoreError):
        R.extract_db(z, dest)
    assert list(dest.iterdir()) == [] and not (tmp_path / "x").exists()


def test_extract_db_too_big_by_header(tmp_path, monkeypatch):
    monkeypatch.setattr(R, "DB_MAX", 10)
    z = make_zip(tmp_path / "b.zip", {"sonar.db": b"x" * 11})
    with pytest.raises(R.RestoreError, match="слишком большой"):
        R.extract_db(z, tmp_path)
    assert not (tmp_path / "sonar.db").exists()


def test_extract_db_accepts_raw_sqlite_and_rejects_junk(backup_db, tmp_path):
    dest = tmp_path / "out"
    dest.mkdir()
    raw = tmp_path / "raw.bin"
    shutil.copyfile(backup_db, raw)
    assert R.extract_db(raw, dest).read_bytes() == backup_db.read_bytes()
    junk = tmp_path / "junk.bin"
    junk.write_bytes(b"not a database at all")
    with pytest.raises(R.RestoreError, match="не zip"):
        R.extract_db(junk, dest)


# ---- preview / apply ----

def test_preview_counts_and_writes_nothing(live, backup_db):
    before = live_likes(live)
    got = R.preview(live, "@FOLZY", backup_db)       # ник без учёта регистра и с @
    assert got == {"user_id": UID, "username": "Folzy", "backup": 10, "live_now": 3, "restore": 7, "keep": 3}
    assert live_likes(live) == before


def test_preview_unknown_user_and_user_without_likes(live, backup_db):
    assert R.preview(live, "nobody", backup_db) == "Нет пользователя @nobody"
    live.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                 ("u_2", 2, "two", "two", "two", now_ms()))
    assert "нет лайков" in R.preview(live, "two", backup_db)


def test_preview_broken_copy(live, tmp_path):
    bad = tmp_path / "bad.db"
    bad.write_bytes(b"SQLite format 3\x00" + b"\xff" * 200)
    got = R.preview(live, "folzy", bad)
    assert isinstance(got, str) and "не читается" in got


def test_apply_restores_once_and_audits(live, backup_db):
    out = R.apply(live, UID, backup_db)
    assert out["restore"] == 7 and live_likes(live) == {f"sc:{i}" for i in range(10)}
    assert R.apply(live, UID, backup_db)["restore"] == 0           # второй раз — нечего возвращать
    rows = live.execute("SELECT admin, action, target, detail FROM admin_audit WHERE action = 'restore_likes'"
                        " ORDER BY id").fetchall()
    assert rows[0]["admin"] == "bot" and rows[0]["target"] == UID
    assert json.loads(rows[0]["detail"]) == {"restored": 7, "keep": 3}


# ---- хендлеры ----

@pytest.fixture
def ctx(live):
    return SimpleNamespace(shower=FakeShower(), accounts=SimpleNamespace(con=live), bot=None,
                           is_owner=lambda uid: uid == OWNER)


@pytest.fixture
def fake_download(monkeypatch, backup_db, tmp_path):
    calls = []

    async def download(msg, dest):
        calls.append(dest)
        make_zip(Path(dest), {"sonar.db": backup_db.read_bytes()})

    monkeypatch.setattr(R, "download", download)
    return calls


def msg_of(uid, size=1000):
    return SimpleNamespace(chat=SimpleNamespace(id=uid), from_user=SimpleNamespace(id=uid),
                           document=SimpleNamespace(file_size=size))


def cbs(screen):
    return [b.cb for row in screen.kb for b in row]


def test_stranger_gets_silence(ctx, fake_download):
    asyncio.run(R.cmd_restore_likes(msg_of(STRANGER), SimpleNamespace(args="folzy"), ctx))
    assert ctx.shower.shown == [] and fake_download == [] and R._pending == {}


def test_owner_flow_preview_then_restore(ctx, live, fake_download):
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="folzy"), ctx))
    screen = ctx.shower.shown[-1][1]
    assert "@Folzy: в бэкапе 10 лайков, сейчас 3. Вернётся 7, уже на месте 3." in screen.html
    assert [b.text for row in screen.kb for b in row] == ["Восстановить 7", "Отмена"]
    assert all(len(c.encode()) <= 64 for c in cbs(screen))
    (token,) = R._pending
    tmpdir = R._pending[token][3]
    assert tmpdir.exists() and not (tmpdir / "upload.bin").exists()

    q = SimpleNamespace(from_user=SimpleNamespace(id=OWNER), data=f"rl:ok:{token}", message=object(), answer=_noop)
    asyncio.run(R.restore_button(q, ctx))
    assert "Вернул 7 лайков @Folzy" in ctx.shower.shown[-1][1].html
    assert live_likes(live) == {f"sc:{i}" for i in range(10)}
    assert R._pending == {} and not tmpdir.exists()
    asyncio.run(R.restore_button(q, ctx))                           # повторное нажатие
    assert "Устарело" in ctx.shower.shown[-1][1].html


async def _noop(*a, **kw):
    return None


def test_cancel_deletes_folder_and_changes_nothing(ctx, live, fake_download):
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="folzy"), ctx))
    (token,) = R._pending
    tmpdir = R._pending[token][3]
    q = SimpleNamespace(from_user=SimpleNamespace(id=OWNER), data=f"rl:no:{token}", message=object(), answer=_noop)
    asyncio.run(R.restore_button(q, ctx))
    assert ctx.shower.shown[-1][1].html == "Отменено." and not tmpdir.exists()
    assert len(live_likes(live)) == 3


def test_button_for_stranger_and_unknown_token(ctx, live, fake_download):
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="folzy"), ctx))
    (token,) = R._pending
    answers = []

    async def answer(text=None, show_alert=False):
        answers.append(text)

    q = SimpleNamespace(from_user=SimpleNamespace(id=STRANGER), data=f"rl:ok:{token}", message=object(), answer=answer)
    asyncio.run(R.restore_button(q, ctx))
    assert answers == ["Только для владельца"] and token in R._pending and len(live_likes(live)) == 3
    q = SimpleNamespace(from_user=SimpleNamespace(id=OWNER), data="rl:ok:zzz", message=object(), answer=_noop)
    asyncio.run(R.restore_button(q, ctx))
    assert "Устарело" in ctx.shower.shown[-1][1].html


def test_nothing_to_restore_has_no_button_and_no_folder(ctx, live, backup_db, fake_download):
    R.apply(live, UID, backup_db)                                   # лайки уже вернули
    ctx.shower.shown.clear()
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="folzy"), ctx))
    screen = ctx.shower.shown[-1][1]
    assert "Вернётся 0" in screen.html and screen.kb == [] and R._pending == {}


def test_unknown_user_missing_name_big_file_and_bad_archive(ctx, monkeypatch, tmp_path):
    async def must_not_download(msg, dest):
        raise AssertionError("не должен качать")

    monkeypatch.setattr(R, "download", must_not_download)
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="ghost"), ctx))
    assert ctx.shower.shown[-1][1].html == "Нет пользователя @ghost"
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args=None), ctx))
    assert "/restore_likes ник" in ctx.shower.shown[-1][1].html
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER, size=R.TG_FILE_MAX + 1), SimpleNamespace(args="folzy"), ctx))
    assert "больше 20 МБ" in ctx.shower.shown[-1][1].html

    async def bad_zip(msg, dest):
        make_zip(Path(dest), {"readme.txt": b"hi"})

    monkeypatch.setattr(R, "download", bad_zip)
    asyncio.run(R.cmd_restore_likes(msg_of(OWNER), SimpleNamespace(args="folzy"), ctx))
    assert "нет файла sonar.db" in ctx.shower.shown[-1][1].html and R._pending == {}


def test_sweep_drops_expired_with_folder(tmp_path):
    folder = tmp_path / "old"
    folder.mkdir()
    R._pending["t"] = (OWNER, UID, folder / "sonar.db", folder, 0.0)
    R.sweep(now=R.PENDING_S - 1)
    assert "t" in R._pending and folder.exists()
    R.sweep(now=R.PENDING_S + 1)
    assert R._pending == {} and not folder.exists()
