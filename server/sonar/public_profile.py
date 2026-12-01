"""Публичный профиль `/@username` (API.md §1 `PublicProfile`): что гость видит на сайте.

Гость — не друг, поэтому раздел виден только при `privacy.<раздел> = everyone` (нет настройки — по умолчанию
`everyone`, как в SETTINGS.md). Скрытый раздел — `null` и его имя в `private`; пустой (ничего не прослушано, лайков
нет) — тоже `null`, но без `private`: сайт прячет блок, а не рисует нули. Сервер ничего не спрашивает у сервисов —
только то, что устройства уже прислали синком, `POST /plays` и `PUT /player/state`.

Аватар — настройка `profile.avatar` (data URL 256×256, её синкают ПК и iPhone): сайту отдаём адрес картинки
`/api/public/users/<ник>/avatar?v=<отпечаток>`, саму картинку — `avatar()`.
"""
from __future__ import annotations

import base64
import binascii
import hashlib
import json
import re
import sqlite3
from collections import defaultdict

from .api.integrations import now_json

SECTIONS = ("now_playing", "stats", "likes", "playlists")
# Раздел «Друзья» (до 8 аватаров, SITE_PROFILE §3) — своя аудитория `privacy.friends`, по умолчанию все.
FRIENDS_SHOWN = 8
LIKES_MAX = 8
PLAYLISTS_MAX = 12
COVERS_MAX = 4
TOP_ARTISTS = 6
SHOWCASE_MAX = 6
DAY_MS = 86400_000
SITE = "https://try-sonar.ru"
# Аватар приложения — 256×256, десятки КБ; больше — не аватар, а чья-то попытка раздать файл через профиль.
AVATAR_MAX = 400 * 1024
TRACKS_LOOKUP_MAX = 2000
_AVATAR_RE = re.compile(r"data:image/(webp|jpeg|png);base64,([A-Za-z0-9+/=]+)", re.ASCII)


def _settings(con: sqlite3.Connection, user_id: str) -> dict:
    rows = con.execute("SELECT key, value_json FROM sync_rows WHERE user_id = ? AND type = 'setting'"
                       " AND (key LIKE 'privacy.%' OR key = 'profile.showcase') AND value_json IS NOT NULL",
                       (user_id,))
    out = {}
    for r in rows:
        try:
            out[r["key"]] = json.loads(r["value_json"])
        except ValueError:
            continue
    return out


def for_viewer(con: sqlite3.Connection, owner_id: str, viewer_id: str | None, settings: dict) -> dict:
    """Настройки приватности глазами смотрящего: каждая аудитория → `everyone` (видно) или `nobody` (скрыто) по правилам
    `friends.visible` (друг видит «только друзья», хозяин — всё). Дальше разделы проверяют только `everyone`."""
    from . import friends
    out = dict(settings)
    for s in (*SECTIONS, "friends"):
        out[f"privacy.{s}"] = "everyone" if friends.visible(con, owner_id, viewer_id, settings.get(f"privacy.{s}")) else "nobody"
    return out


def _open(settings: dict, section: str) -> bool:
    return settings.get(f"privacy.{section}", "everyone") == "everyone"


def _text(v) -> str:
    return v.strip() if isinstance(v, str) else ""


def _int(v) -> int:
    return int(v) if isinstance(v, (int, float)) and not isinstance(v, bool) and v > 0 else 0


def public_track(card, ref: str | None = None) -> dict | None:
    """Карточка `Track` клиента → `PublicTrack`; без названия — не показываем."""
    if not isinstance(card, dict):
        return None
    title = _text(card.get("title"))
    if not title:
        return None
    return {"ref": ref or _text(card.get("ref")), "title": title, "artist": _text(card.get("artist")),
            "cover_url": _text(card.get("cover_url")) or None, "duration_ms": _int(card.get("duration_ms")) or None}


def _rows(con: sqlite3.Connection, user_id: str, kind: str):
    for r in con.execute("SELECT key, value_json FROM sync_rows WHERE user_id = ? AND type = ? AND value_json IS NOT NULL",
                         (user_id, kind)):
        try:
            value = json.loads(r["value_json"])
        except ValueError:
            continue
        if isinstance(value, dict):
            yield r["key"], value


def _is_image(kind: str, data: bytes) -> bool:
    if kind == "png":
        return data.startswith(b"\x89PNG\r\n\x1a\n")
    if kind == "jpeg":
        return data.startswith(b"\xff\xd8\xff")
    return data[:4] == b"RIFF" and data[8:12] == b"WEBP"


_avatar_cache: dict[tuple, tuple[bytes, str, str] | None] = {}
AVATAR_CACHE_MAX = 300


def avatar(con: sqlite3.Connection, user_id: str) -> tuple[bytes, str, str] | None:
    """Аватар из настройки `profile.avatar`: (байты, тип, отпечаток). Не картинка или слишком большая — нет аватара.
    Разбор (JSON, base64, sha256) — один раз на версию строки синка (`rev`): списки друзей зовут его на каждого."""
    r = con.execute("SELECT rev, length(value_json) AS n, substr(value_json, -64) AS tail FROM sync_rows WHERE user_id = ?"
                    " AND type = 'setting' AND key = 'profile.avatar' AND value_json IS NOT NULL", (user_id,)).fetchone()
    if r is None:
        return None
    key = (user_id, r["rev"], r["n"], r["tail"])
    if key in _avatar_cache:
        return _avatar_cache[key]
    found = _avatar_parse(con, user_id)
    if len(_avatar_cache) >= AVATAR_CACHE_MAX:
        _avatar_cache.clear()
    _avatar_cache[key] = found
    return found


def _avatar_parse(con: sqlite3.Connection, user_id: str) -> tuple[bytes, str, str] | None:
    r = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'setting' AND key = 'profile.avatar'"
                    " AND value_json IS NOT NULL", (user_id,)).fetchone()
    if r is None:
        return None
    try:
        value = json.loads(r["value_json"])
    except ValueError:
        return None
    m = _AVATAR_RE.fullmatch(value) if isinstance(value, str) and len(value) < AVATAR_MAX * 2 else None
    if m is None:
        return None
    try:
        data = base64.b64decode(m.group(2), validate=True)
    except (binascii.Error, ValueError):
        return None
    if not data or len(data) > AVATAR_MAX or not _is_image(m.group(1), data):
        return None
    return data, f"image/{m.group(1)}", hashlib.sha256(data).hexdigest()[:12]


def avatar_url(username: str | None, found: tuple[bytes, str, str] | None) -> str | None:
    return f"{SITE}/api/public/users/{username}/avatar?v={found[2]}" if found and username else None


def player(con: sqlite3.Connection, user_id: str, now: int) -> tuple[dict | None, dict | None]:
    """(сейчас слушает, последнее): играет — трек с позицией на момент снимка (`updated_at`, досчитывает сайт, как
    `/oauth/now`); не играет — последний трек плеера и когда о нём слышали."""
    r = con.execute("SELECT state_json, heartbeat_at FROM player_state WHERE user_id = ?", (user_id,)).fetchone()
    if r is None or not r["state_json"]:
        return None, None
    try:
        state = json.loads(r["state_json"])
    except ValueError:
        return None, None
    if not isinstance(state, dict):
        return None, None
    track = public_track(state.get("track"), state.get("ref"))
    if track is None:
        return None, None
    live = now_json(state, r["heartbeat_at"], now)
    if live["is_playing"]:
        return {**track, "position_ms": live["position_ms"], "updated_at": live["updated_at"]}, None
    return None, ({"track": track, "at": r["heartbeat_at"]} if r["heartbeat_at"] else None)


def now_playing(con: sqlite3.Connection, user_id: str, now: int) -> dict | None:
    return player(con, user_id, now)[0]


def _covers(con: sqlite3.Connection, user_id: str, settings: dict) -> dict[str, str]:
    """ref → обложка из карточек самого пользователя: у прослушиваний обложек нет. Только из того, что гостю и так
    открыто: Любимые — если открыты, плейлисты — открытые и не спрятанные; скрытое обложкой не просвечивает."""
    out: dict[str, str] = {}

    def take(card, fallback: str = "") -> None:
        if not isinstance(card, dict):
            return
        ref, cover = _text(card.get("ref")) or fallback, _text(card.get("cover_url"))
        if ref and cover.startswith("https://"):
            out.setdefault(ref, cover)

    if _open(settings, "likes"):
        for key, v in _rows(con, user_id, "like"):
            take(v.get("track"), key)
    if _open(settings, "playlists"):
        hidden_ids = settings.get("privacy.hidden_playlists")
        hidden = set(hidden_ids) if isinstance(hidden_ids, list) else set()
        shown = {pid for pid, v in _rows(con, user_id, "playlist") if not v.get("hidden") and pid not in hidden}
        for _, v in _rows(con, user_id, "playlist_item"):
            if v.get("playlist_id") in shown:
                take(v.get("track"))
    return out


def _artist_covers(con: sqlite3.Connection, user_id: str, names: list[str], settings: dict) -> dict[str, str]:
    """Исполнитель → обложка его самого слушаемого трека, у которого обложка известна."""
    if not names:
        return {}
    known = _covers(con, user_id, settings)
    marks = ",".join("?" * len(names))
    plays = con.execute(f"SELECT artist, ref, COUNT(*) n FROM plays WHERE user_id = ? AND artist IN ({marks})"
                        " GROUP BY artist, ref ORDER BY n DESC, ref", (user_id, *names)).fetchall()
    # чего нет в карточках — одним запросом из общей таблицы треков, а не по запросу на трек
    missing = list({r["ref"] for r in plays if r["ref"] not in known})[:TRACKS_LOOKUP_MAX]
    for at in range(0, len(missing), 400):
        part = missing[at:at + 400]
        for t in con.execute(f"SELECT ref, artwork_url FROM tracks WHERE ref IN ({','.join('?' * len(part))})", part):
            if _text(t["artwork_url"]).startswith("https://"):
                known[t["ref"]] = t["artwork_url"]
    out: dict[str, str] = {}
    for r in plays:
        if r["artist"] not in out and r["ref"] in known:
            out[r["artist"]] = known[r["ref"]]
    return out


def _streak(days: set[int], today: int) -> int:
    """Дней подряд с прослушиваниями, считая сегодня или вчера (вечером ещё не слушал — серия не сгорает)."""
    day = today if today in days else today - 1
    n = 0
    while day in days:
        n += 1
        day -= 1
    return n


def stats(con: sqlite3.Connection, user_id: str, now: int, settings: dict | None = None) -> tuple[dict | None, list[dict]]:
    r = con.execute("SELECT COUNT(*) n, COALESCE(SUM(listened_ms), 0) ms, COUNT(DISTINCT ref) tracks,"
                    " COUNT(DISTINCT artist) artists FROM plays WHERE user_id = ?", (user_id,)).fetchone()
    if not r["n"]:
        return None, []
    days = {row[0] for row in con.execute("SELECT DISTINCT played_at / ? FROM plays WHERE user_id = ?", (DAY_MS, user_id))}
    top = [{"name": a["artist"], "plays": a["n"], "avatar_url": None, "cover_url": None, "ref": None} for a in con.execute(
        "SELECT artist, COUNT(*) n FROM plays WHERE user_id = ? AND artist != '' GROUP BY artist"
        " ORDER BY n DESC, artist LIMIT ?", (user_id, TOP_ARTISTS))]
    covers = _artist_covers(con, user_id, [a["name"] for a in top], settings or {})
    for a in top:
        a["cover_url"] = covers.get(a["name"])
    return ({"plays": r["n"], "total_ms": r["ms"], "tracks": r["tracks"], "artists": r["artists"],
             "streak_days": _streak(days, now // DAY_MS)}, top)


RHYTHM_DAYS = 30
TOP_TRACKS = 5


def rhythm(con: sqlite3.Connection, user_id: str, now: int) -> list[int]:
    """Минуты музыки по дням за последние `RHYTHM_DAYS` (старые первыми, сегодня — последний) — полоса «ритм» на сайте
    (COMMUNITY Э5). Импорт истории не считается: это не то, как человек слушает в Sonar."""
    today = now // DAY_MS
    since = (today - RHYTHM_DAYS + 1) * DAY_MS
    by_day = {r[0]: r[1] for r in con.execute(
        "SELECT played_at / ? d, SUM(listened_ms) FROM plays WHERE user_id = ? AND played_at >= ?"
        " AND (context IS NULL OR context != 'import') GROUP BY d", (DAY_MS, user_id, since))}
    return [round((by_day.get(d) or 0) / 60_000) for d in range(today - RHYTHM_DAYS + 1, today + 1)]


def top_tracks(con: sqlite3.Connection, user_id: str, now: int) -> list[dict]:
    """Топ треков за 7 дней с обложками. Карточки — из общего кэша `tracks` и лайков (как у чартов), а не только из
    открытого гостю, как в `_covers`: раскрывается лишь название и обложка трека, который владелец сам слушал при
    открытой статистике; кто ещё его лайкнул — не видно."""
    from .charts import _card
    out = []
    for r in con.execute("SELECT ref, COUNT(*) n FROM plays WHERE user_id = ? AND played_at >= ? AND ref NOT LIKE 'local:%'"
                         " AND ref NOT LIKE 'ext:%' AND (context IS NULL OR context != 'import') GROUP BY ref"
                         " ORDER BY n DESC, ref LIMIT ?", (user_id, now - 7 * DAY_MS, TOP_TRACKS * 3)):
        card = _card(con, r["ref"])
        if card:
            out.append({"ref": card["ref"], "title": card["title"], "artist": card["artist"], "cover_url": card["cover_url"],
                        "plays": r["n"]})
        if len(out) >= TOP_TRACKS:
            break
    return out


def likes(con: sqlite3.Connection, user_id: str) -> dict | None:
    liked = [(_int(v.get("added_at")), ref, v.get("track")) for ref, v in _rows(con, user_id, "like")
             if v.get("kind", "track") == "track"]
    if not liked:
        return None
    liked.sort(key=lambda x: x[0], reverse=True)
    tracks = [t for _, ref, card in liked if (t := public_track(card, ref))][:LIKES_MAX]
    return {"count": len(liked), "tracks": tracks}


def _position(item: dict) -> float:
    p = item.get("position")
    return p if isinstance(p, (int, float)) else 0


def playlists(con: sqlite3.Connection, user_id: str, hidden_ids) -> tuple[list[dict] | None, int]:
    from .collab import member_playlists   # не наверху: collab → friends → public_profile
    hidden = set(hidden_ids) if isinstance(hidden_ids, list) else set()
    # чужие совместные (где он участник) в его профиле не показываем: их приватность ведёт владелец
    hidden |= member_playlists(con, user_id)
    lists = {pid: v for pid, v in _rows(con, user_id, "playlist") if not v.get("hidden") and pid not in hidden}
    if not lists:
        return None, 0
    items = defaultdict(list)
    for _, v in _rows(con, user_id, "playlist_item"):
        if v.get("playlist_id") in lists:
            items[v["playlist_id"]].append(v)
    out = []
    for pid, v in lists.items():
        rows = sorted(items[pid], key=_position)
        cards = [it["track"] for it in rows if isinstance(it.get("track"), dict)]
        covers = list(dict.fromkeys(c for card in cards if (c := _text(card.get("cover_url")))))[:COVERS_MAX]
        out.append({"id": pid, "name": _text(v.get("name")) or "Плейлист", "track_count": len(rows),
                    "duration_ms": sum(_int(card.get("duration_ms")) for card in cards), "covers": covers,
                    "_at": _int(v.get("updated_at"))})
    out.sort(key=lambda p: (-p["_at"], p["name"]))
    return [{k: p[k] for k in p if k != "_at"} for p in out[:PLAYLISTS_MAX]], len(out)


def showcase(settings: dict) -> list[dict]:
    raw = settings.get("profile.showcase")
    if not isinstance(raw, list):
        return []
    hidden_ids = settings.get("privacy.hidden_playlists")
    hidden = set(hidden_ids) if isinstance(hidden_ids, list) else set()
    out = []
    for s in raw:
        if not isinstance(s, dict) or not _text(s.get("title")) or s.get("ref") in hidden:
            continue
        if s.get("kind") == "playlist" and not _open(settings, "playlists"):
            continue
        out.append({"kind": _text(s.get("kind")), "ref": _text(s.get("ref")), "title": _text(s.get("title")),
                    "subtitle": _text(s.get("subtitle")), "cover_url": _text(s.get("cover_url")) or None})
    return out[:SHOWCASE_MAX]


def friends_block(con: sqlite3.Connection, uid: str, viewer_id: str | None = None) -> dict | None:
    """Друзья профиля: сколько и первые 8 (свежие сверху), аватары разбираются только у этих восьми. Пусто — null."""
    from . import friends
    count = friends.listing_count(con, uid, viewer_id)
    if not count:
        return None
    people = friends.listing(con, uid, viewer_id, FRIENDS_SHOWN)
    return {"count": count, "users": [{k: p[k] for k in ("username", "display_name", "avatar_url")} for p in people]}


def build(con: sqlite3.Connection, user: sqlite3.Row, now: int, viewer_id: str | None = None) -> dict:
    """`viewer_id` — кто смотрит (сессия на сайте или в приложении), None — гость. Друг видит разделы «только друзья»."""
    from . import friends, subs
    uid = user["id"]
    settings = for_viewer(con, uid, viewer_id, _settings(con, uid))
    private = [s for s in SECTIONS if not _open(settings, s)]
    friends_open = _open(settings, "friends")
    if not friends_open:
        private.append("friends")
    stat, top = stats(con, uid, now, settings) if "stats" not in private else (None, [])
    pls, pl_count = (playlists(con, uid, settings.get("privacy.hidden_playlists"))
                     if "playlists" not in private else (None, 0))
    playing, last = player(con, uid, now) if "now_playing" not in private else (None, None)
    return {
        "username": user["username"], "display_name": user["display_name"], "number": user["number"],
        "avatar_url": avatar_url(user["username"], avatar(con, uid)), "created_at": user["created_at"],
        "now": now, "now_playing": playing, "last_played": last,
        "stats": stat, "top_artists": top,
        # ритм и топ недели — только при открытой статистике (COMMUNITY Э5)
        "listening_rhythm": rhythm(con, uid, now) if stat else None,
        "top_tracks": top_tracks(con, uid, now) if stat else [],
        "deep": subs.active(con, uid, now) is not None,
        "likes": None if "likes" in private else likes(con, uid),
        "playlists": pls, "playlist_count": pl_count,
        "showcase": showcase(settings),
        "friends": friends_block(con, uid, viewer_id) if friends_open else None,
        # общих друзей — только вошедшему, не себе и только если список друзей ему открыт
        "mutual": friends.mutual_count(con, uid, viewer_id) if viewer_id and viewer_id != uid and friends_open else None,
        "private": private,
    }


OG_TEXT = {"ru": "Профиль слушателя в Sonar", "en": "A listener’s profile on Sonar", "uk": "Профіль слухача в Sonar",
           "es": "Perfil de oyente en Sonar", "de": "Hörerprofil bei Sonar", "pl": "Profil słuchacza w Sonar"}


def og(con: sqlite3.Connection, user: sqlite3.Row, lang: str) -> dict:
    """Open Graph страницы профиля (`shares.inject`): «Имя (@ник)», аватар или карточка сайта — ссылка в Telegram
    выглядит карточкой. Цифр и треков тут нет: превью не должно показывать больше, чем открыто приватностью."""
    name, nick = _text(user["display_name"]) or user["username"], user["username"]
    image = avatar_url(nick, avatar(con, user["id"]))
    return {"title": f"{name} (@{nick})", "description": OG_TEXT.get(lang, OG_TEXT["en"]),
            "url": f"{SITE}{'' if lang == 'ru' else '/' + lang}/@{nick}",
            "image": image or f"{SITE}/og/{lang}/home.png", "square": bool(image)}
