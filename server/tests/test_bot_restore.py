"""Локальная распаковка, предварительный просмотр и импорт лайков."""
import asyncio
import json
import shutil
import sqlite3
import zipfile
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
    assert rows[0]["admin"] == "local-cli" and rows[0]["target"] == UID
    assert json.loads(rows[0]["detail"]) == {"restored": 7, "keep": 3}


def test_bot_points_owner_to_local_import(live):
    ctx = SimpleNamespace(shower=FakeShower(), is_owner=lambda uid: uid == OWNER)
    for uid in (STRANGER, OWNER):
        message = SimpleNamespace(chat=SimpleNamespace(id=uid), from_user=SimpleNamespace(id=uid))
        asyncio.run(R.cmd_restore_likes(message, ctx))
    assert len(ctx.shower.shown) == 1
    assert "BACKUP_RESTORE.md" in ctx.shower.shown[0][1].html
    assert len(live_likes(live)) == 3


def test_local_import_previews_then_applies(live, backup_db, tmp_path, capsys):
    from sonar.restore_likes import main

    target = tmp_path / "target.db"
    with sqlite3.connect(target) as db:
        live.backup(db)
    args = [str(backup_db), "--target", str(target), "--user", "folzy"]
    assert main(args) == 0
    previewed = json.loads(capsys.readouterr().out)
    assert previewed["applied"] is False and previewed["restore"] == 7
    assert main(args + ["--apply"]) == 0
    assert json.loads(capsys.readouterr().out)["restore"] == 7
    assert main(args + ["--apply"]) == 0
    assert json.loads(capsys.readouterr().out)["restore"] == 0
