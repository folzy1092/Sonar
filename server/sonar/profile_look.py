"""Вид профиля глазами других (SETTINGS_NEXT «Профиль», API.md §1 `look`): картинки профиля и стиль ника.

Всё это — настройки `profile.*`, которые синкают ПК и iPhone. Картинки (аватар 256×256, баннер 900×300, фон
960×540) — data URL; наружу отдаём адрес `/api/public/users/<ник>/<вид>?v=<отпечаток>`, саму картинку — `image()`.
Стиль ника, цвет, раскладка и ссылки проверяются по тем же спискам, что `windows/src/lib/profile-look.ts`
(**списки менять в обоих местах**): чужое значение — как будто настройки нет.
"""
from __future__ import annotations

import base64
import binascii
import hashlib
import json
import re
import sqlite3
from urllib.parse import urlsplit

SITE = "https://try-sonar.ru"
IMAGE_KEYS = {"avatar": "profile.avatar", "banner": "profile.banner", "background": "profile.background"}
# Аватар — десятки КБ; баннер и фон в WebP — до пары сотен. Больше — не картинка профиля, а попытка раздать файл.
IMAGE_MAX = {"avatar": 400 * 1024, "banner": 700 * 1024, "background": 700 * 1024}
_IMAGE_RE = re.compile(r"data:image/(webp|jpeg|png);base64,([A-Za-z0-9+/=]+)", re.ASCII)
_cache: dict[tuple, tuple[bytes, str, str] | None] = {}
CACHE_MAX = 300
# Считаем и байты: фон до 700 КБ, а у сервера 512 МБ на всё — триста фонов памяти не по карману.
CACHE_BYTES = 24 * 1024 * 1024
_cache_bytes = 0

COLORS = ("red", "orange", "yellow", "lime", "green", "teal", "blue", "violet", "pink", "white")
NICK_FONTS = ("default", "caveat", "marck", "pacifico", "lobster", "amatic", "pixel", "retro", "russo", "unbounded",
              "tektur", "dela")
NICK_EFFECTS = ("none", "shimmer", "neon", "cartoon", "highlight", "3d", "retro")
LAYOUTS = ("avatar", "big_name", "banner", "center")
TELEGRAM_HOSTS = ("t.me", "telegram.me", "telegram.dog")
DISCORD_HOSTS = ("discord.gg", "discord.com", "discordapp.com")
LINKS_MAX = 5
LINK_MAX_LEN = 300
STATUS_MAX = 80
BIO_MAX = 190
# стиль ника нужен и в списках «Вместе» — там читаем только эти ключи
NICK_KEYS = ("profile.color", "profile.nick_font", "profile.nick_effect", "profile.nick_color2")
LOOK_KEYS = (*NICK_KEYS, "profile.layout", "profile.status", "profile.bio", "profile.links")


def _is_image(kind: str, data: bytes) -> bool:
    if kind == "png":
        return data.startswith(b"\x89PNG\r\n\x1a\n")
    if kind == "jpeg":
        return data.startswith(b"\xff\xd8\xff")
    return data[:4] == b"RIFF" and data[8:12] == b"WEBP"


def image(con: sqlite3.Connection, user_id: str, kind: str) -> tuple[bytes, str, str] | None:
    """Картинка профиля `kind` (avatar · banner · background): (байты, тип, отпечаток). Не картинка или слишком
    большая — картинки нет. Разбор (JSON, base64, sha256) — один раз на версию строки синка: списки друзей зовут
    аватар на каждого."""
    key = IMAGE_KEYS.get(kind)
    if key is None:
        return None
    r = con.execute("SELECT rev, length(value_json) AS n, substr(value_json, -64) AS tail FROM sync_rows WHERE user_id = ?"
                    " AND type = 'setting' AND key = ? AND value_json IS NOT NULL", (user_id, key)).fetchone()
    if r is None:
        return None
    mark = (user_id, kind, r["rev"], r["n"], r["tail"])
    if mark in _cache:
        return _cache[mark]
    row = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'setting' AND key = ?"
                      " AND value_json IS NOT NULL", (user_id, key)).fetchone()
    found = _parse(row["value_json"], IMAGE_MAX[kind]) if row else None
    _remember(mark, found)
    return found


def _remember(mark: tuple, found: tuple[bytes, str, str] | None) -> None:
    global _cache_bytes
    size = len(found[0]) if found else 0
    if len(_cache) >= CACHE_MAX or _cache_bytes + size > CACHE_BYTES:
        _cache.clear()
        _cache_bytes = 0
    _cache[mark] = found
    _cache_bytes += size


def avatar_urls(con: sqlite3.Connection, names: dict[str, str]) -> dict[str, str | None]:
    """Только аватары уже отобранных участников. На попаданиях в кэш не копируем base64 в Python."""
    out = {}
    ids = list(names)
    key = IMAGE_KEYS["avatar"]
    for start in range(0, len(ids), 250):
        part = ids[start:start + 250]
        marks = ",".join("?" * len(part))
        missing = []
        for uid, rev, length, tail in con.execute(
            f"SELECT user_id, rev, length(value_json), substr(value_json, -64) FROM sync_rows"
            f" WHERE type = 'setting' AND key = ? AND user_id IN ({marks}) AND value_json IS NOT NULL",
            (key, *part),
        ):
            mark = (uid, "avatar", rev, length, tail)
            cached = _cache.get(mark, ...)
            if cached is not ...:
                out[uid] = image_url(names[uid], "avatar", cached)
            else:
                missing.append(uid)
        if not missing:
            continue
        marks = ",".join("?" * len(missing))
        # Читаем по одной картинке. Метку берём из той же версии строки, что и сами данные.
        for uid, rev, raw in con.execute(
            f"SELECT user_id, rev, value_json FROM sync_rows"
            f" WHERE type = 'setting' AND key = ? AND user_id IN ({marks}) AND value_json IS NOT NULL",
            (key, *missing),
        ):
            found = _parse(raw, IMAGE_MAX["avatar"])
            _remember((uid, "avatar", rev, len(raw), raw[-64:]), found)
            out[uid] = image_url(names[uid], "avatar", found)
    return out


def _parse(raw: str, limit: int) -> tuple[bytes, str, str] | None:
    try:
        value = json.loads(raw)
    except ValueError:
        return None
    m = _IMAGE_RE.fullmatch(value) if isinstance(value, str) and len(value) < limit * 2 else None
    if m is None:
        return None
    try:
        data = base64.b64decode(m.group(2), validate=True)
    except (binascii.Error, ValueError):
        return None
    if not data or len(data) > limit or not _is_image(m.group(1), data):
        return None
    return data, f"image/{m.group(1)}", hashlib.sha256(data).hexdigest()[:12]


def image_url(username: str | None, kind: str, found: tuple[bytes, str, str] | None) -> str | None:
    return f"{SITE}/api/public/users/{username}/{kind}?v={found[2]}" if found and username else None


def read_settings(con: sqlite3.Connection, user_ids: list[str], keys: tuple[str, ...]) -> dict[str, dict]:
    out: dict[str, dict] = {uid: {} for uid in user_ids}
    if not user_ids:
        return out
    users = ",".join("?" for _ in user_ids)
    names = ",".join("?" for _ in keys)
    for r in con.execute(f"SELECT user_id, key, value_json FROM sync_rows WHERE type = 'setting'"
                         f" AND user_id IN ({users}) AND key IN ({names}) AND value_json IS NOT NULL",
                         (*user_ids, *keys)):
        try:
            out[r["user_id"]][r["key"]] = json.loads(r["value_json"])
        except ValueError:
            continue
    return out


def _pick(value, allowed: tuple[str, ...], default: str) -> str:
    return value if isinstance(value, str) and value in allowed else default


def _nick(s: dict) -> dict:
    """Стиль ника — только заданное: у ника без стиля ответ не пухнет."""
    out = {
        "color": _pick(s.get("profile.color"), COLORS, ""),
        "nick_font": _pick(s.get("profile.nick_font"), NICK_FONTS, "default"),
        "nick_effect": _pick(s.get("profile.nick_effect"), NICK_EFFECTS, "none"),
        "nick_color2": _pick(s.get("profile.nick_color2"), COLORS, ""),
    }
    return {k: v for k, v in out.items() if v not in ("", "default", "none")}


def nick_styles(con: sqlite3.Connection, user_ids: list[str]) -> dict[str, dict]:
    """Стиль ника пачкой — для списков «Вместе»: {user_id: {color?, nick_font?, nick_effect?, nick_color2?}}."""
    return {uid: _nick(s) for uid, s in read_settings(con, user_ids, NICK_KEYS).items()}


def _link(value) -> dict | None:
    """Ссылка профиля. Тип — по домену, как `parseLink` на ПК: присланному `kind` не верим, иначе любой сайт
    рисовался бы значком Telegram."""
    if not isinstance(value, dict) or not isinstance(value.get("url"), str):
        return None
    url = value["url"].strip()
    try:
        parts = urlsplit(url)
        host = (parts.hostname or "").lower()
    except ValueError:
        return None
    if parts.scheme not in ("http", "https") or "." not in host or len(url) > LINK_MAX_LEN:
        return None
    host = host.removeprefix("www.")
    kind = "telegram" if host in TELEGRAM_HOSTS else "discord" if host in DISCORD_HOSTS else "site"
    return {"kind": kind, "url": url}


def _text(value, limit: int) -> str:
    return value.strip()[:limit] if isinstance(value, str) else ""


def look(con: sqlite3.Connection, user_id: str, username: str | None) -> dict:
    """`look`: шапка профиля как у хозяина — стиль ника, цвет, раскладка, статус, «о себе», ссылки, баннер и фон."""
    s = read_settings(con, [user_id], LOOK_KEYS)[user_id]
    raw_links = s.get("profile.links")
    links: list[dict] = []
    for item in raw_links if isinstance(raw_links, list) else []:
        link = _link(item)
        if link and all(x["url"] != link["url"] for x in links):
            links.append(link)
    return {
        **_nick(s),
        "layout": _pick(s.get("profile.layout"), LAYOUTS, "avatar"),
        "status": _text(s.get("profile.status"), STATUS_MAX),
        "bio": _text(s.get("profile.bio"), BIO_MAX),
        "links": links[:LINKS_MAX],
        "banner_url": image_url(username, "banner", image(con, user_id, "banner")),
        "background_url": image_url(username, "background", image(con, user_id, "background")),
    }
