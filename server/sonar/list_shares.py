"""Публичные страницы плейлиста и альбома (docs/PACK_2.md §7, API.md «Ссылки»): `try-sonar.ru/p/<код>`.

Имя, обложка и до 200 треков на момент «Поделиться». Без `source` — снимок: тот же снимок от того же человека — тот
же код, новых — 20 в сутки на человека. С `source` (id плейлиста на клиенте, решение владельца 2026-12-07) ссылка
живая: тот же код, состав обновляется при каждой отправке, повторы в лимит не идут. Ник (`by`) ставит сервер из сессии, телу не верим. Треки — только
сервисов, которые умеет страница трека (`shares.SERVICES`, id по `shares.ID_RE`): локальные файлы и прочее выкидываем.
"""
from __future__ import annotations

import hashlib
import json
import re
import secrets
import sqlite3

from . import shares
from .db import now_ms, tx

KINDS = ("playlist", "album")
TRACKS_MAX = 200
TOTAL_MAX = 100_000
BODY_MAX = 256 * 1024
DAILY_NEW = 20
DAY_MS = 24 * 3600 * 1000
SOURCE_RE = re.compile(r"[A-Za-z0-9:_-]{1,80}")

# «N треков» на языках сайта: (одна, несколько, много) — для en/es/de две формы
_TRACKS = {"ru": ("трек", "трека", "треков"), "uk": ("трек", "треки", "треків"), "pl": ("utwór", "utwory", "utworów"),
           "en": ("track", "tracks", "tracks"), "es": ("canción", "canciones", "canciones"), "de": ("Titel", "Titel", "Titel")}
_SLAVIC = ("ru", "uk", "pl")


class ListShareLimit(Exception):
    pass


def tracks_word(n: int, lang: str) -> str:
    one, few, many = _TRACKS.get(lang, _TRACKS["en"])
    if lang not in _SLAVIC:
        return f"{n} {one if n == 1 else many}"
    if lang == "pl":
        if n == 1:
            return f"{n} {one}"
        return f"{n} {few if n % 10 in (2, 3, 4) and n % 100 not in (12, 13, 14) else many}"
    if n % 10 == 1 and n % 100 != 11:
        return f"{n} {one}"
    return f"{n} {few if n % 10 in (2, 3, 4) and n % 100 not in (12, 13, 14) else many}"


def _track(raw) -> dict | None:
    if not isinstance(raw, dict) or not isinstance(raw.get("ref"), str):
        return None
    service, _, ident = raw["ref"].partition(":")
    if service not in shares.SERVICES or not shares.ID_RE[service].fullmatch(ident):
        return None
    title = shares._clip(raw.get("title"))
    if not title:
        return None
    out: dict = {"ref": f"{service}:{ident}", "title": title, "artist": shares._clip(raw.get("artist"))}
    d = raw.get("duration_ms")
    if isinstance(d, (int, float)) and not isinstance(d, bool) and 0 < d < 6 * 3600 * 1000:
        out["duration_ms"] = round(d)
    if shares.valid_cover(raw.get("cover_url")):
        out["cover_url"] = raw["cover_url"]
    return out


def normalize(raw) -> dict | None:
    """Чистый снимок или None: вид, имя, хотя бы один годный трек."""
    if not isinstance(raw, dict) or raw.get("kind") not in KINDS:
        return None
    name = shares._clip(raw.get("name"))
    items = raw.get("tracks") if isinstance(raw.get("tracks"), list) else []
    tracks, seen = [], set()
    for t in (_track(x) for x in items[:TRACKS_MAX * 2]):
        if t and t["ref"] not in seen:  # повтор того же трека выпадает, первый остаётся (как клиенты)
            seen.add(t["ref"])
            tracks.append(t)
    tracks = tracks[:TRACKS_MAX]
    if not name or not tracks:
        return None
    out: dict = {"kind": raw["kind"], "name": name, "tracks": tracks}
    artist = shares._clip(raw.get("artist"))
    if artist:
        out["artist"] = artist
    if shares.valid_cover(raw.get("cover")):
        out["cover"] = raw["cover"]
    total = raw.get("total")
    # в плейлисте больше 200 — клиент шлёт первые 200 и сколько всего; меньше, чем пришло, не бывает
    if isinstance(total, int) and not isinstance(total, bool) and len(tracks) < total <= TOTAL_MAX:
        out["total"] = total
    return out


def _key(d: dict) -> str:
    return hashlib.sha256(json.dumps(d, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def source_of(raw) -> str | None:
    """`source` из тела — id плейлиста на клиенте (`pl:<id>`): 1–80 символов `[A-Za-z0-9:_-]`. Кривой — None (не ошибка)."""
    s = raw.get("source") if isinstance(raw, dict) else None
    return s if isinstance(s, str) and SOURCE_RE.fullmatch(s) else None


# Точный статус есть лишь у уже выданного кода. Закрытие необратимо для
# этого URL. Старые клиенты не могут повторно открыть его фоновым обновлением.
def unavailable(con: sqlite3.Connection, code: str, now: int | None = None) -> tuple[int, str] | None:
    if not shares.CODE_RE.fullmatch(code or ""):
        return 404, "not_found"
    r = con.execute("SELECT retired, expires_at FROM list_shares WHERE code = ?", (code,)).fetchone()
    if not r:
        return 404, "not_found"
    if r["retired"] == "deleted":
        return 404, "share_deleted"
    if r["retired"] == "closed":
        return 403, "share_closed"
    if r["expires_at"] is not None and r["expires_at"] <= (now if now is not None else now_ms()):
        return 410, "share_expired"
    return None


def retire(con: sqlite3.Connection, user_id: str, code: str, reason: str) -> bool:
    if reason not in ("closed", "deleted") or not shares.CODE_RE.fullmatch(code or ""):
        return False
    return con.execute(
        "UPDATE list_shares SET retired = ?, data_json = '{}' WHERE code = ? AND user_id = ?"
        " AND (retired IS NULL OR retired = ?)", (reason, code, user_id, reason)).rowcount == 1


def create(con: sqlite3.Connection, user_id: str, raw, now: int | None = None) -> str:
    with tx(con):
        return _create(con, user_id, raw, now)


def _create(con: sqlite3.Connection, user_id: str, raw, now: int | None = None) -> str:
    """Код снимка: тот же снимок от того же человека — прежний код (в лимит не идёт); новых — `DAILY_NEW` в сутки.

    С `source` ссылка живая: пара (user_id, source) — один код навсегда, каждая отправка заменяет состав в той же
    строке (`created_at` не трогаем), в дневной лимит это не идёт. Конфликта с `UNIQUE (user_id, snap_key)` нет по
    построению: у строк с `source` `snap_key` — не хеш состава, а `sha256("src:" + source)`, он постоянный и состав
    его не меняет; у строк без `source` это хеш состава, и такие хеши с хешем от «src:…» не пересекаются. Поэтому
    «тот же состав, но другой source» (и тот же состав без source) — отдельные строки, они друг другу не мешают.
    Без `source` — прежний снимок: тот же состав — тот же код."""
    d = normalize(raw)
    if d is None:
        raise shares.ShareError("Нечем делиться")
    now = now or now_ms()
    source = source_of(raw)
    key = _key(d) if source is None else hashlib.sha256(f"src:{source}".encode()).hexdigest()
    data = json.dumps(d, ensure_ascii=False)

    def existing() -> str | None:
        if source is None:
            row = con.execute("SELECT code FROM list_shares WHERE user_id = ? AND snap_key = ?", (user_id, key)).fetchone()
        else:
            row = con.execute("SELECT code FROM list_shares WHERE user_id = ? AND source = ?", (user_id, source)).fetchone()
        return row["code"] if row else None

    def refresh(code: str) -> str:
        if source is not None:
            con.execute("UPDATE list_shares SET data_json = ?, snap_key = ?, kind = ? WHERE code = ?", (data, key, d["kind"], code))
        return code

    code = existing()
    if raw.get("update") is True and (not code or raw.get("publish") is True or not source):
        raise shares.ShareError("Нет действующей ссылки")
    if code and unavailable(con, code, now):
        if raw.get("publish") is not True:
            raise shares.ShareError("Ссылка больше не действует")
        # Ротация в одной транзакции. Код остаётся занятым, новая ссылка учитывается в дневном лимите.
        con.execute("UPDATE list_shares SET data_json = '{}', snap_key = 'retired:' || code, source = NULL WHERE code = ?", (code,))
        code = None
    if code:
        return refresh(code)
    made = con.execute("SELECT COUNT(*) FROM list_shares WHERE user_id = ? AND created_at > ?",
                       (user_id, now - DAY_MS)).fetchone()[0]
    if made >= DAILY_NEW:
        raise ListShareLimit()
    lifetime = raw.get("lifetime_ms")
    if lifetime is not None and (type(lifetime) is not int or not 1 <= lifetime <= 365 * DAY_MS):
        raise shares.ShareError("Проверь срок ссылки")
    expires = now + lifetime if lifetime else None
    for _ in range(8):
        code = "".join(secrets.choice(shares.ALPHABET) for _ in range(shares.CODE_LEN))
        try:
            con.execute("INSERT INTO list_shares (code, user_id, snap_key, kind, data_json, created_at, source, expires_at) VALUES (?,?,?,?,?,?,?,?)",
                        (code, user_id, key, d["kind"], data, now, source, expires))
            return code
        except sqlite3.IntegrityError:
            # тот же снимок (или тот же source) успел записать параллельный запрос — отдаём его код
            found = existing()
            if found:
                return refresh(found)
            continue
    raise shares.ShareError("Не получилось выдать код, попробуй ещё раз")


def get(con: sqlite3.Connection, code: str) -> dict | None:
    if unavailable(con, code):
        return None
    r = con.execute("SELECT l.data_json, u.username, u.banned FROM list_shares l JOIN users u ON u.id = l.user_id"
                    " WHERE l.code = ?", (code,)).fetchone()
    if r is None:
        return None
    try:
        data = json.loads(r["data_json"])
    except ValueError:
        return None
    data.pop("by", None)
    # забанен — снимок открывается без ника, как короткая ссылка трека
    if r["username"] and not r["banned"] and shares.BY_RE.fullmatch(r["username"]):
        data["by"] = r["username"]
    return data


def track_share(con: sqlite3.Connection, code: str, ref: str) -> dict | None:
    service, _, ident = ref.partition(":")
    if service not in shares.SERVICES or not shares.ID_RE[service].fullmatch(ident):
        return None
    snapshot = get(con, code)
    if not snapshot:
        return None
    for item in snapshot["tracks"]:
        if item["ref"] == ref:
            data = {"src": service, "ids": {service: ident}, "t": item["title"], "a": item["artist"]}
            if item.get("duration_ms"):
                data["d"] = round(item["duration_ms"] / 1000)
            if item.get("cover_url"):
                data["c"] = item["cover_url"]
            if service == "yt":  # snapshots do not establish that SoundCloud allows a full embed
                data["play"] = service
            if snapshot.get("by"):
                data["by"] = snapshot["by"]
            return data
    return None


def url(code: str, lang: str = "ru") -> str:
    return f"{shares.SITE}{'' if lang == 'ru' else '/' + lang}/p/{code}"


def og(d: dict, code: str, lang: str) -> dict:
    """Open Graph снимка: имя (у альбома — «Альбом — Артист»), «N треков · @ник», обложка или обложка первого трека."""
    title = f"{d['name']} — {d['artist']}" if d.get("artist") else d["name"]
    parts = [tracks_word(d.get("total") or len(d["tracks"]), lang)]
    if d.get("by"):
        parts.append(f"@{d['by']}")
    cover = shares.big_cover(d.get("cover") or next((t["cover_url"] for t in d["tracks"] if t.get("cover_url")), None))
    return {"title": title, "description": " · ".join(parts), "url": url(code, lang),
            "image": cover or f"{shares.SITE}/og/{lang}/playlist.png", "square": bool(cover)}


def page(html: str, d: dict, code: str, lang: str) -> str:
    kind = "music.album" if d["kind"] == "album" else "music.playlist"
    return shares.inject(html, og(d, code, lang), lang, kind=kind)


def record_open(con: sqlite3.Connection, code: str, who: str, now: int | None = None) -> bool:
    """Открытие снимка `who` (`u:<id>` или `ip:<адрес>`): `opens` растёт не чаще раза в сутки на пару (код, кто);
    владелец своё не накручивает. → True, если засчитано. Строки старше 7 суток стираем: за неделю считаем по ним."""
    now = now or now_ms()
    if unavailable(con, code, now):
        return False
    r = con.execute("SELECT user_id FROM list_shares WHERE code = ?", (code,)).fetchone()
    if r is None or who == f"u:{r['user_id']}":
        return False
    day = now // DAY_MS
    if con.execute("INSERT OR IGNORE INTO list_share_opens (code, who, day) VALUES (?,?,?)", (code, who, day)).rowcount == 0:
        return False
    con.execute("UPDATE list_shares SET opens = opens + 1 WHERE code = ?", (code,))
    con.execute("DELETE FROM list_share_opens WHERE day < ?", (day - 6,))
    return True


def record_save(con: sqlite3.Connection, code: str, user_id: str, now: int | None = None) -> bool | None:
    """«Сохранить к себе»: раз на пользователя, свой снимок не считается. → None, если кода нет; True — засчитано."""
    if unavailable(con, code, now):
        return None
    r = con.execute("SELECT user_id FROM list_shares WHERE code = ?", (code,)).fetchone()
    if r is None:
        return None
    if r["user_id"] == user_id:
        return False
    if con.execute("INSERT OR IGNORE INTO list_share_saves (code, user_id, at) VALUES (?,?,?)",
                   (code, user_id, now or now_ms())).rowcount == 0:
        return False
    con.execute("UPDATE list_shares SET saves = saves + 1 WHERE code = ?", (code,))
    return True
