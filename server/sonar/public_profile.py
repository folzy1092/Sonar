"""Публичный профиль `/@username` (API.md §1 `PublicProfile`): что гость видит на сайте.

Гость — не друг, поэтому раздел виден только при `privacy.<раздел> = everyone` (нет настройки — по умолчанию
`everyone`, как в SETTINGS.md). Скрытый раздел — `null` и его имя в `private`; пустой (ничего не прослушано, лайков
нет) — тоже `null`, но без `private`: сайт прячет блок, а не рисует нули. Сервер ничего не спрашивает у сервисов —
только то, что устройства уже прислали синком, `POST /plays` и `PUT /player/state`.

Аватар, баннер, фон и стиль ника — `profile_look` (настройки `profile.*`, их синкают ПК и iPhone): сайту отдаём
непрозрачный адрес аватара и адреса баннера/фона `/api/public/users/<ник>/<вид>?v=<отпечаток>` и `look` — шапку профиля как у хозяина.
"""
from __future__ import annotations

import json
import re
import sqlite3
import unicodedata
from collections import defaultdict
from urllib.parse import urlsplit

from . import profile_look
from .now_playing import now_json
from .onboarding_artists import ARTIST_ID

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
TRACKS_LOOKUP_MAX = 2000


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


def avatar(con: sqlite3.Connection, user_id: str) -> tuple[bytes, str, str] | None:
    """Аватар из настройки `profile.avatar`: (байты, тип, отпечаток) — разбор и кэш в `profile_look.image`."""
    return profile_look.image(con, user_id, "avatar")


def avatar_url(con: sqlite3.Connection, user_id: str, found: tuple[bytes, str, str] | None) -> str | None:
    return profile_look.avatar_url(con, user_id, found)


def player(con: sqlite3.Connection, user_id: str, now: int) -> tuple[dict | None, dict | None]:
    """(сейчас слушает, последнее): играет — трек с позицией на момент снимка (`updated_at`, досчитывает сайт, как
    `/oauth/now`); не играет — последний трек плеера и когда о нём слышали."""
    r = con.execute("SELECT state_json, heartbeat_at FROM player_state WHERE user_id = ?", (user_id,)).fetchone()
    return player_card(r, now)


def player_card(r: sqlite3.Row | None, now: int) -> tuple[dict | None, dict | None]:
    """Общий формат для профиля и уже прочитанных состояний друзей."""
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


def hidden_playlists(con: sqlite3.Connection, user_id: str, settings: dict) -> set[str]:
    """Плейлисты, которых гость не видит нигде (список, витрина, обложки, счётчик, страница плейлиста): спрятанные
    «от других» (`privacy.hidden_playlists`), скрытые из «Все» (`hidden` строки) и чужие совместные (где он участник —
    их приватность ведёт владелец). Единое место: правило раньше жило в четырёх копиях, и витрина о двух из трёх забывала."""
    from .collab import member_playlists   # не наверху: collab → friends → public_profile
    ids = settings.get("privacy.hidden_playlists")
    if isinstance(ids, str):   # на телефоне массив лежит JSON-строкой (`HiddenPlaylists`); синк обычно переводит, но не гадаем
        try:
            ids = json.loads(ids)
        except ValueError:
            ids = None
    hidden = {i for i in ids if isinstance(i, str)} if isinstance(ids, list) else set()
    hidden |= member_playlists(con, user_id)
    hidden |= {pid for pid, v in _rows(con, user_id, "playlist") if v.get("hidden")}
    return hidden


def hidden_of(con: sqlite3.Connection, user_id: str) -> set[str]:
    """`hidden_playlists` по сохранённым настройкам человека — для мест, где настроек под рукой нет («Популярные»)."""
    return hidden_playlists(con, user_id, _settings(con, user_id))


def _open_cards(con: sqlite3.Connection, user_id: str, settings: dict):
    """Карточки треков пользователя, которые гостю и так открыты: Любимые — если открыты, плейлисты — открытые и не
    спрятанные. (запасной ref из ключа лайка, карточка)."""
    if _open(settings, "likes"):
        for key, v in _rows(con, user_id, "like"):
            if v.get("kind", "track") == "track" and isinstance(v.get("track"), dict):
                yield key, v["track"]
    if _open(settings, "playlists"):
        hidden = hidden_playlists(con, user_id, settings)
        shown = {pid for pid, _ in _rows(con, user_id, "playlist") if pid not in hidden}
        for _, v in _rows(con, user_id, "playlist_item"):
            if v.get("playlist_id") in shown and isinstance(v.get("track"), dict):
                yield "", v["track"]


def _covers(con: sqlite3.Connection, user_id: str, settings: dict) -> dict[str, str]:
    """ref → обложка из карточек самого пользователя: у прослушиваний обложек нет. Только из того, что гостю и так
    открыто (`_open_cards`); скрытое обложкой не просвечивает."""
    out: dict[str, str] = {}
    for key, card in _open_cards(con, user_id, settings):
        ref, cover = _text(card.get("ref")) or key, _text(card.get("cover_url"))
        if ref and cover.startswith("https://"):
            out.setdefault(ref, cover)
    return out


def _artist_name(name: str) -> str:
    return " ".join(unicodedata.normalize("NFC", name).casefold().split())


def _image_https(value) -> str | None:
    url = _text(value)
    if len(url) > 2048 or any(c.isspace() for c in url):
        return None
    try:
        parsed = urlsplit(url)
        return url if parsed.scheme == "https" and parsed.hostname and not parsed.username and not parsed.password else None
    except ValueError:
        return None


# Only globally comparable recordings can bridge two independent accounts. Local IDs,
# opaque cache keys, malformed values and provider *artist* refs are not recording IDs.
_BRIDGE_TRACK = re.compile(r"(?:sc:[1-9][0-9]{0,20}|ym:[1-9][0-9]{0,20}|sp:[A-Za-z0-9]{22}|yt:[A-Za-z0-9_-]{11})")


def artist_cards(con: sqlite3.Connection, user_id: str, names: list[str], settings: dict,
                 peer: tuple[str, dict] | None = None) -> dict[str, dict[str, str | bool | None]]:
    """У владельца — точный видимый кредит; у второго участника — только тот же видимый трек.
    Не склеиваем одноименных артистов, разные платформы и закрытые коллекции. Изображения
    намеренно вычисляются после кэша рейтинга, включая отсутствие после отзыва видимости."""
    if not names or not _open(settings, "stats"):
        return {}
    wanted = {_artist_name(n) for n in names}
    matches: dict[str, dict[str, str | None]] = defaultdict(dict)
    covers: dict[str, str] = {}
    linked_tracks: dict[str, set[str]] = defaultdict(set)

    def visit(key, card, other=False):
        track = _text(card.get("ref")) or key
        if peer and (not _BRIDGE_TRACK.fullmatch(track) or (key and key != track)):
            track = ""
        display = _artist_name(_text(card.get("artist")))
        if peer and not other and display in wanted:
            if track:
                linked_tracks[track].add(display)
            if cover := _image_https(card.get("cover_url")):
                covers.setdefault(display, cover)
        credits = card.get("artists")
        if not isinstance(credits, list):
            return
        for a in credits:
            if not isinstance(a, dict):
                continue
            name = _artist_name(_text(a.get("name")))
            if name not in wanted or (other and name not in linked_tracks.get(track, ())):
                continue
            ref = _text(a.get("ref"))
            prefix, sep, suffix = ref.partition(":")
            pattern = ARTIST_ID.get(prefix[:-1]) if prefix.endswith("a") else None
            if not sep or pattern is None or not pattern.fullmatch(suffix):
                continue
            # This bridge proves a credit on the same provider's recording. A different
            # service's artist ID needs an explicit cross-provider identity, not a homonym.
            if other and prefix[:-1] != track.partition(":")[0]:
                continue
            if peer and not other and track:
                linked_tracks[track].add(name)
            by_ref = matches[name]
            by_ref[ref] = by_ref.get(ref) or _image_https(a.get("avatar_url"))

    for key, card in _open_cards(con, user_id, settings):
        visit(key, card)
    if peer and _open(peer[1], "stats") and linked_tracks:
        for key, card in _open_cards(con, *peer):
            visit(key, card, other=True)
    out = {}
    for name in names:
        key = _artist_name(name)
        cards = matches.get(key, {})
        row = {}
        if len(cards) == 1:
            ref, avatar = next(iter(cards.items()))
            row.update(ref=ref, avatar_url=avatar, ref_verified=True)
        if peer and key in covers:
            row["cover_url"] = covers[key]
        if row:
            out[name] = row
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
    names = [a["name"] for a in top]
    covers = _artist_covers(con, user_id, names, settings or {})
    cards = artist_cards(con, user_id, names, settings or {})
    for a in top:
        a["cover_url"] = covers.get(a["name"])
        a.update(cards.get(a["name"], {}))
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
    shown = [t for _, ref, card in liked if (t := public_track(card, ref))]
    if not shown:
        return None
    # count — как у `likes_page`: только карточки, которые гость может увидеть, иначе «и ещё N» не исчезнет
    return {"count": len(shown), "tracks": shown[:LIKES_MAX]}


PAGE_MAX = 50
PLAYLIST_TRACKS_MAX = 1000


def likes_page(con: sqlite3.Connection, uid: str, viewer_id: str | None, after: int, limit: int,
               *, preview_friend: bool | None = None) -> dict | None:
    """Любимые целиком, страницами («и ещё N» в профиле, FIXES Э5в §1): `after` — сколько уже показано. Раздел
    закрыт для смотрящего — None (тот же ответ, что «такого нет»)."""
    settings = (for_viewer(con, uid, viewer_id, _settings(con, uid)) if preview_friend is None
                else _preview_settings(con, uid, preview_friend))
    if not _open(settings, "likes"):
        return None
    liked = [(_int(v.get("added_at")), ref, v.get("track")) for ref, v in _rows(con, uid, "like")
             if v.get("kind", "track") == "track"]
    liked.sort(key=lambda x: x[0], reverse=True)
    tracks = [t for _, ref, card in liked if (t := public_track(card, ref))]
    after = max(0, after)
    page = tracks[after:after + max(1, min(limit, PAGE_MAX))]
    end = after + len(page)
    return {"count": len(tracks), "tracks": page, "next": end if end < len(tracks) else None}


def playlist_tracks(con: sqlite3.Connection, uid: str, viewer_id: str | None, pid: str) -> dict | None:
    """Открытый плейлист профиля с треками (FIXES Э5в §1): те же правила, что у списка плейлистов в профиле —
    раздел открыт смотрящему, плейлист не скрыт и не чужой совместный. Иначе None."""
    settings = for_viewer(con, uid, viewer_id, _settings(con, uid))
    if not _open(settings, "playlists"):
        return None
    if pid in hidden_playlists(con, uid, settings):
        return None
    meta = next((v for key, v in _rows(con, uid, "playlist") if key == pid), None)
    if meta is None:
        return None
    rows = sorted((v for _, v in _rows(con, uid, "playlist_item") if v.get("playlist_id") == pid), key=_position)
    cards = [it["track"] for it in rows if isinstance(it.get("track"), dict)]
    shown = [t for card in cards if (t := public_track(card))]
    covers = list(dict.fromkeys(c for card in cards if (c := _text(card.get("cover_url")))))[:COVERS_MAX]
    # truncated — в плейлисте больше треков, чем отдано: клиент не должен сохранять «весь» плейлист урезанным молча
    return {"id": pid, "name": _text(meta.get("name")) or "Плейлист", "track_count": len(rows),
            "duration_ms": sum(_int(card.get("duration_ms")) for card in cards), "covers": covers,
            "tracks": shown[:PLAYLIST_TRACKS_MAX], "truncated": len(shown) > PLAYLIST_TRACKS_MAX}


def _position(item: dict) -> float:
    p = item.get("position")
    return p if isinstance(p, (int, float)) else 0


def playlists(con: sqlite3.Connection, user_id: str, settings: dict) -> tuple[list[dict] | None, int]:
    hidden = hidden_playlists(con, user_id, settings)
    lists = {pid: v for pid, v in _rows(con, user_id, "playlist") if pid not in hidden}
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


def showcase(con: sqlite3.Connection, user_id: str, settings: dict) -> list[dict]:
    raw = settings.get("profile.showcase")
    if not isinstance(raw, list):
        return []
    hidden = hidden_playlists(con, user_id, settings)
    out = []
    for s in raw:
        if not isinstance(s, dict) or not _text(s.get("title")):
            continue
        ref = _text(s.get("ref"))
        if s.get("kind") == "playlist" and (not ref or ref in hidden or not _open(settings, "playlists")):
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
    settings = for_viewer(con, user["id"], viewer_id, _settings(con, user["id"]))
    return _project(con, user, now, viewer_id, settings)


def _preview_settings(con: sqlite3.Connection, uid: str, friend: bool) -> dict:
    from .friends import visible_to_other
    settings = _settings(con, uid)
    for section in (*SECTIONS, "friends"):
        key = "privacy." + section
        settings[key] = "everyone" if visible_to_other(settings.get(key), lambda: friend) else "nobody"
    return settings


def preview(con: sqlite3.Connection, user: sqlite3.Row, now: int, *, friend: bool) -> dict:
    """Условный друг без личных полей конкретного зрителя, например общих друзей."""
    settings = _preview_settings(con, user["id"], friend)
    result = _project(con, user, now, None, settings)
    fields = {
        "now_playing": ("now_playing", "last_played"),
        "stats": ("stats", "top_artists", "listening_rhythm", "top_tracks"),
        "likes": ("likes",),
        "playlists": ("playlists", "playlist_count"),
        "friends": ("friends",),
    }
    result.pop("mutual")
    for section in result.pop("private"):
        for field in fields[section]:
            result.pop(field)
    return result


def _project(con: sqlite3.Connection, user: sqlite3.Row, now: int, viewer_id: str | None, settings: dict) -> dict:
    from . import friends, subs
    uid = user["id"]
    private = [s for s in SECTIONS if not _open(settings, s)]
    friends_open = _open(settings, "friends")
    if not friends_open:
        private.append("friends")
    stat, top = stats(con, uid, now, settings) if "stats" not in private else (None, [])
    pls, pl_count = (playlists(con, uid, settings)
                     if "playlists" not in private else (None, 0))
    playing, last = player(con, uid, now) if "now_playing" not in private else (None, None)
    return {
        "username": user["username"], "display_name": user["display_name"], "number": user["number"],
        "avatar_url": avatar_url(con, uid, avatar(con, uid)), "created_at": user["created_at"],
        "now": now, "now_playing": playing, "last_played": last,
        "stats": stat, "top_artists": top,
        # ритм и топ недели — только при открытой статистике (COMMUNITY Э5)
        "listening_rhythm": rhythm(con, uid, now) if stat else None,
        "top_tracks": top_tracks(con, uid, now) if stat else [],
        "deep": subs.effective(con, uid, now) is not None,
        "likes": None if "likes" in private else likes(con, uid),
        "playlists": pls, "playlist_count": pl_count,
        "showcase": showcase(con, uid, settings),
        "look": profile_look.look(con, uid, user["username"]),
        "friends": friends_block(con, uid, viewer_id) if friends_open else None,
        # общих друзей — только вошедшему, не себе и только если список друзей ему открыт
        "mutual": friends.mutual_count(con, uid, viewer_id) if viewer_id and viewer_id != uid and friends_open else None,
        "private": private,
    }


OG_TEXT = {"ru": "Профиль слушателя в Sonar", "en": "A listener’s profile on Sonar", "uk": "Профіль слухача в Sonar",
           "es": "Perfil de oyente en Sonar", "de": "Hörerprofil bei Sonar", "pl": "Profil słuchacza w Sonar"}


def og(con: sqlite3.Connection, user: sqlite3.Row, lang: str) -> dict:
    """Open Graph страницы профиля (`shares.inject`): «Имя (@ник)» и картинка `og.png` (`profile_og.py`) — ссылка в
    Telegram выглядит карточкой. На картинке только то, что видит гость: часы музыки — при открытой статистике."""
    name, nick = _text(user["display_name"]) or user["username"], user["username"]
    return {"title": f"{name} (@{nick})", "description": OG_TEXT.get(lang, OG_TEXT["en"]),
            "url": f"{SITE}{'' if lang == 'ru' else '/' + lang}/@{nick}",
            "image": f"{SITE}/api/public/users/{nick}/og.png?lang={lang}", "square": False}
