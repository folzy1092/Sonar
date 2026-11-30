"""Короткие ссылки «Поделиться» (docs/PACK_1.md §2, API.md «Ссылки»): `try-sonar.ru/t/<код>`.

Тело — тот же объект, что в хэше длинной ссылки (`site/src/lib/share-link.ts`, `normalize` здесь — его порт: лишнее и
битое выкидываем). Ник (`by`) ставит сервер из сессии, телу не верим. Один и тот же трек от того же человека — тот же
код. Страницу `/t/<код>` отдаёт сервер: страница трека сайта с Open Graph этого трека — карточка в Telegram и Discord.
"""
from __future__ import annotations

import json
import re
import secrets
import sqlite3
import string
from html import escape
from urllib.parse import urlsplit

from .db import now_ms

VERSION = 1
TEXT_MAX = 160
CODE_LEN = 7
ALPHABET = string.digits + string.ascii_letters
CODE_RE = re.compile(r"[0-9A-Za-z]{7}", re.ASCII)
SERVICES = ("ym", "sc", "yt", "sp")
# как в JS сайта: \d и \w — только ASCII, совпадение — вся строка (fullmatch, без «\n» в конце)
ID_RE = {"ym": re.compile(r"\d{1,12}", re.ASCII), "sc": re.compile(r"\d{1,14}", re.ASCII),
         "yt": re.compile(r"[\w-]{11}", re.ASCII), "sp": re.compile(r"[A-Za-z0-9]{22}", re.ASCII)}
SC_PATH_RE = re.compile(r"[\w-]{1,80}/[\w-]{1,160}", re.ASCII)
BY_RE = re.compile(r"[A-Za-z0-9_.]{3,32}", re.ASCII)  # ник — по правилам логина, с точкой
COVER_HOST_RE = re.compile(r"(?:i\d?\.sndcdn\.com|avatars\.yandex\.net|i\d?\.ytimg\.com|(?:lh\d|yt\d)\.googleusercontent\.com"
                           r"|i\.scdn\.co|[\w-]+\.spotifycdn\.com)", re.ASCII)
LANGS = ("ru", "en", "uk", "es", "de", "pl")
LOCALES = {"ru": "ru_RU", "en": "en_US", "uk": "uk_UA", "es": "es_ES", "de": "de_DE", "pl": "pl_PL"}
BODY_MAX = 8 * 1024
SITE = "https://try-sonar.ru"

NAMES = {"ym": {"ru": "Яндекс Музыка", "uk": "Яндекс Музика"}, "sc": {}, "yt": {}, "sp": {}}
DEFAULT_NAMES = {"ym": "Yandex Music", "sc": "SoundCloud", "yt": "YouTube Music", "sp": "Spotify"}
LISTEN = {"ru": "Слушать в Sonar", "en": "Listen in Sonar", "uk": "Слухати в Sonar", "es": "Escuchar en Sonar",
          "de": "In Sonar hören", "pl": "Słuchaj w Sonar"}


class ShareError(ValueError):
    pass


def _clip(v) -> str:
    one = re.sub(r"\s+", " ", v).strip() if isinstance(v, str) else ""
    return one if len(one) <= TEXT_MAX else one[:TEXT_MAX - 1] + "…"


def valid_cover(url) -> bool:
    if not isinstance(url, str) or len(url) > 400:
        return False
    try:
        u = urlsplit(url)
    except ValueError:
        return False
    return (u.scheme == "https" and not u.username and not u.password and u.port is None
            and bool(COVER_HOST_RE.fullmatch(u.hostname or "")))


def normalize(raw) -> dict | None:
    """Порт `normalize` из `share-link.ts`: чистые данные или None."""
    if not isinstance(raw, dict) or raw.get("v") != VERSION:
        return None
    t, a, src = _clip(raw.get("t")), _clip(raw.get("a")), raw.get("src")
    if not t or src not in SERVICES:
        return None
    raw_ids = raw.get("ids") if isinstance(raw.get("ids"), dict) else {}
    ids = {s: raw_ids[s] for s in SERVICES if isinstance(raw_ids.get(s), str) and ID_RE[s].fullmatch(raw_ids[s])}
    out: dict = {"t": t, "a": a, "src": src, "ids": ids}
    d = raw.get("d")
    if isinstance(d, (int, float)) and not isinstance(d, bool) and 0 < d < 6 * 3600:
        out["d"] = round(d)
    if valid_cover(raw.get("c")):
        out["c"] = raw["c"]
    if isinstance(raw.get("sl"), str) and SC_PATH_RE.fullmatch(raw["sl"]):
        out["sl"] = raw["sl"]
    if raw.get("play") in ("yt", "sc") and raw["play"] in ids:
        out["play"] = raw["play"]
    return out


def _key(d: dict) -> str:
    # без id (их не прошло ни одного) — по названию и исполнителю, чтобы два «Intro» разных людей не склеились
    who = {"t": d["t"], "a": d["a"]} if not d["ids"] else {}
    return json.dumps({"src": d["src"], "ids": d["ids"], **who}, sort_keys=True, ensure_ascii=False)


def create(con: sqlite3.Connection, user_id: str, raw, now: int | None = None, refresh: bool = True) -> str:
    """Код короткой ссылки: тот же трек от того же человека — прежний код (данные освежаются; `refresh=False` — не
    трогать готовый: инлайн бота не должен затирать `sl` / `play` ссылки, которой хозяин поделился сам). Ник не храним:
    его подставляет `get` из `users` — сменил @username, старые ссылки показывают новый."""
    d = normalize(raw)
    if d is None:
        raise ShareError("Нечем делиться")
    key, data = _key(d), json.dumps(d, ensure_ascii=False)
    row = con.execute("SELECT code FROM shares WHERE user_id = ? AND track_key = ?", (user_id, key)).fetchone()
    if row:
        if refresh:
            con.execute("UPDATE shares SET data_json = ? WHERE code = ?", (data, row["code"]))
        return row["code"]
    for _ in range(8):
        code = "".join(secrets.choice(ALPHABET) for _ in range(CODE_LEN))
        try:
            con.execute("INSERT INTO shares (code, user_id, track_key, data_json, created_at) VALUES (?,?,?,?,?)",
                        (code, user_id, key, data, now or now_ms()))
            return code
        except sqlite3.IntegrityError:
            continue
    raise ShareError("Не получилось выдать код, попробуй ещё раз")


def get(con: sqlite3.Connection, code: str) -> dict | None:
    if not CODE_RE.fullmatch(code or ""):
        return None
    r = con.execute("SELECT s.data_json, u.username, u.banned FROM shares s JOIN users u ON u.id = s.user_id"
                    " WHERE s.code = ?", (code,)).fetchone()
    if r is None:
        return None
    try:
        data = json.loads(r["data_json"])
    except ValueError:
        return None
    data.pop("by", None)
    if r["username"] and not r["banned"] and BY_RE.fullmatch(r["username"]):
        data["by"] = r["username"]
    return data


def url(code: str, lang: str = "ru") -> str:
    return f"{SITE}{'' if lang == 'ru' else '/' + lang}/t/{code}"


def big_cover(c: str | None) -> str | None:
    """Обложка покрупнее для превью: SoundCloud `-large` → `-t500x500`, Яндекс `…/200x200` → `…/600x600`."""
    if not c:
        return None
    c = re.sub(r"-(?:large|t\d+x\d+|crop)\.(jpg|png)$", r"-t500x500.\1", c)
    return re.sub(r"/\d{2,4}x\d{2,4}$", "/600x600", c) if "avatars.yandex.net" in c else c


def og(d: dict, code: str, lang: str) -> dict:
    """Open Graph трека: «Название — Артист», «Слушать в Sonar · сервисы», обложка или карточка сайта."""
    title = f"{d['t']} — {d['a']}" if d.get("a") else d["t"]
    services = [s for s in SERVICES if s in d.get("ids", {})] or [d["src"]]
    names = ", ".join(NAMES[s].get(lang, DEFAULT_NAMES[s]) for s in services)
    cover = big_cover(d.get("c"))
    return {"title": title, "description": f"{LISTEN.get(lang, LISTEN['en'])} · {names}", "url": url(code, lang),
            "image": cover or f"{SITE}/og/{lang}/track.png", "square": bool(cover)}


_HEAD_OG = re.compile(r'\s*<meta (?:property="og:[^"]+"|name="twitter:[^"]+"|name="description") content="[^"]*"\s*/?>')
_TITLE = re.compile(r"<title>[^<]*</title>")


def inject(html: str, m: dict, lang: str, kind: str = "music.song") -> str:
    """Страница сайта с Open Graph из `m` (`title`, `description`, `url`, `image`, `square`) вместо своего."""
    e = lambda s: escape(s, quote=True)  # noqa: E731
    tags = (f'<meta name="description" content="{e(m["description"])}" />'
            f'<meta property="og:type" content="{kind}" /><meta property="og:site_name" content="Sonar" />'
            f'<meta property="og:locale" content="{LOCALES.get(lang, "ru_RU")}" />'
            f'<meta property="og:title" content="{e(m["title"])}" />'
            f'<meta property="og:description" content="{e(m["description"])}" />'
            f'<meta property="og:url" content="{e(m["url"])}" /><meta property="og:image" content="{e(m["image"])}" />'
            + ('' if m["square"] else '<meta property="og:image:width" content="1200" /><meta property="og:image:height" content="630" />')
            + '<meta name="twitter:card" content="summary_large_image" />')
    html = _HEAD_OG.sub("", html)
    title = f"<title>{e(m['title'])} · Sonar</title>"
    html = _TITLE.sub(lambda _: title, html, count=1)   # функцией: «\» в названии — не шаблон замены
    return html.replace("</head>", tags + "</head>", 1)


def page(html: str, d: dict, code: str, lang: str) -> str:
    """Страница трека сайта с Open Graph этого трека (данные страница всё равно берёт из `/api/share/<код>`)."""
    return inject(html, og(d, code, lang), lang)
