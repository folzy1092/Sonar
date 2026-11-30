"""Импорт истории прослушиваний из выгрузки ListenBrainz / Last.fm (`POST /plays/import`, docs/LASTFM_EXIT.md §3).

Файл — строки JSON `{"ts": <unix-с>, "artist": "...", "title": "...", "album": "...", "mbid": "..."}` (одинаковый у
`tools/export_listenbrainz.py` и `tools/export_lastfm.py`). Каждая запись → строка `plays`:
- трек ищется по исполнителю и названию среди уже известных Sonar карточек — сначала Любимые и плейлисты самого
  пользователя (`sync_rows`), потом общий кэш `tracks`; из нескольких сервисов берётся в порядке `ym → sc → yt → sp`
  (как резерв из другого сервиса, ПК `services/fallback.rs`);
- не нашлось — ref `ext:<16 hex>` от исполнителя и названия, карточка (название, исполнитель) пишется в `tracks`,
  чтобы статистика показывала имя;
- длительность прослушивания неизвестна: берётся длина найденного трека, иначе `EST_MS` (оценка для минут в статистике).
Повтор не дублирует: ключ — пользователь + время + исполнитель + название (`plays_imported`), и прослушивание, уже
записанное самим Sonar в пределах `NEAR_MS` с тем же исполнителем и названием, второй раз не добавляется.
"""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import unicodedata
from dataclasses import dataclass, field

from .db import now_ms, tx

EST_MS = 210_000            # средний трек 3,5 мин — когда длина неизвестна
NEAR_MS = 5 * 60_000        # Sonar сам уже записал это прослушивание (окно ± 5 мин)
MIN_TS = 1_009_843_200      # 2002-01-01 — раньше Last.fm не было
SERVICE_ORDER = ("ym", "sc", "yt", "sp")
BATCH = 400               # строк на транзакцию: пачка держит event loop, на 25 % vCPU — не дольше ~100 мс

_FEAT = re.compile(r"\s*[\(\[](?:feat|ft|prod|with)\.?\s[^\)\]]*[\)\]]", re.I)
_SPACE = re.compile(r"[^\w]+", re.U)


def norm(s: str) -> str:
    """Ключ для сравнения: без регистра, диакритики, «(feat. …)» и знаков."""
    s = unicodedata.normalize("NFKD", _FEAT.sub("", s or "")).casefold()
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    return _SPACE.sub(" ", s).strip()


def first_artist(artist: str) -> str:
    """Первый исполнитель из «A, B» / «A & B» / «A feat. B»: у сервисов они записаны по-разному."""
    # без «,» и «x»: «Tyler, The Creator» и «Lil Nas X» — один исполнитель
    return re.split(r"\s*(?:&|\bfeat\.?\s|\bft\.?\s|\+)\s*", artist or "", maxsplit=1, flags=re.I)[0]


def ext_ref(artist: str, title: str) -> str:
    return "ext:" + hashlib.sha1(f"{norm(artist)}\x00{norm(title)}".encode()).hexdigest()[:16]


def _rank(ref: str) -> int:
    p = ref.split(":", 1)[0]
    return SERVICE_ORDER.index(p) if p in SERVICE_ORDER else len(SERVICE_ORDER)


@dataclass
class Index:
    """(исполнитель, название) → лучший ref и длина. Собирается один раз на импорт."""
    # ключ → (ref, длина, приоритет): меньший приоритет лучше
    by_key: dict[tuple[str, str], tuple[str, int | None, tuple[int, int]]] = field(default_factory=dict)
    # ref → (исполнитель, название) в виде `norm`: узнать прослушивание, которое Sonar записал сам (у него в plays только ref)
    known: dict[str, tuple[str, str]] = field(default_factory=dict)

    def add(self, ref: str, artist: str, title: str, duration_ms: int | None, own: bool) -> None:
        if not ref or ref.startswith("ext:") or not title:
            return
        self.known.setdefault(ref, (norm(artist), norm(title)))
        for a in {norm(artist), norm(first_artist(artist))}:
            key = (a, norm(title))
            if not key[0] or not key[1]:
                continue
            have = self.by_key.get(key)
            # свои карточки (own) важнее общего кэша: их пользователь точно может сыграть
            score = (0 if own else 1, _rank(ref))
            if have is None or score < have[2]:
                self.by_key[key] = (ref, duration_ms, score)

    def find(self, artist: str, title: str) -> tuple[str, int | None] | None:
        t = norm(title)
        for a in (norm(artist), norm(first_artist(artist))):
            hit = self.by_key.get((a, t))
            if hit:
                return hit[0], hit[1]
        return None


def build_index(con: sqlite3.Connection, user_id: str) -> Index:
    idx = Index()
    for row in con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type IN ('like', 'playlist_item')"
                           " AND value_json IS NOT NULL", (user_id,)):
        try:
            t = (json.loads(row["value_json"]) or {}).get("track") or {}
        except (ValueError, AttributeError):
            continue
        if isinstance(t, dict) and isinstance(t.get("ref"), str):
            d = t.get("duration_ms")
            idx.add(t["ref"], str(t.get("artist") or ""), str(t.get("title") or ""), d if isinstance(d, int) else None, True)
    # `ext:` — карточки самого импорта, сопоставлять с ними нечего
    for r in con.execute("SELECT ref, title, artist, duration_ms FROM tracks WHERE ref NOT LIKE 'ext:%'"):
        idx.add(r["ref"], r["artist"], r["title"], r["duration_ms"], False)
    return idx


@dataclass
class Result:
    read: int = 0       # строк в файле
    added: int = 0      # новых прослушиваний
    matched: int = 0    # из них сопоставлено с треком сервиса
    skipped: int = 0    # уже были (повтор импорта или записал сам Sonar)
    bad: int = 0        # не разобрались

    def json(self) -> dict:
        return {"read": self.read, "added": self.added, "matched": self.matched, "skipped": self.skipped, "bad": self.bad}


def parse_line(line: str, now_s: int) -> tuple[int, str, str] | None:
    """Строка выгрузки → (ts в мс, исполнитель, название) или None, если мусор."""
    line = line.strip()
    if not line:
        return None
    try:
        rec = json.loads(line)
    except ValueError:
        return None
    if not isinstance(rec, dict):
        return None
    ts, artist, title = rec.get("ts"), rec.get("artist"), rec.get("title")
    if isinstance(ts, bool) or not isinstance(ts, (int, float)) or not MIN_TS <= ts <= now_s + 86400:
        return None
    if not isinstance(artist, str) or not isinstance(title, str) or not artist.strip() or not title.strip():
        return None
    return int(ts) * 1000, artist.strip()[:300], title.strip()[:300]


def _already_played(con: sqlite3.Connection, user_id: str, at: int, artist: str, title: str, idx: Index,
                    ref: str | None) -> bool:
    """Sonar сам записал это прослушивание: время рядом и тот же трек — тот же ref, что нашёлся по названию, или ref,
    чьё название и исполнитель (из карточек синка и `tracks`) совпадают. У `POST /plays` в базе только ref и исполнитель."""
    a, t = norm(artist), norm(title)
    for r in con.execute("SELECT ref, artist FROM plays WHERE user_id = ? AND played_at BETWEEN ? AND ?"
                         " AND context IS NOT 'import'", (user_id, at - NEAR_MS, at + NEAR_MS)):
        if ref and r["ref"] == ref:
            return True
        k = idx.known.get(r["ref"])
        if k and k[1] == t and (k[0] == a or norm(r["artist"]) == a):
            return True
    return False


def import_batch(con: sqlite3.Connection, user_id: str, lines: list[str], idx: Index, res: Result) -> None:
    """Одна пачка строк — одна транзакция (сервер между пачками отвечает другим)."""
    now_s = now_ms() // 1000
    now = now_ms()
    with tx(con):
        for line in lines:
            if not line.strip():
                continue
            res.read += 1
            rec = parse_line(line, now_s)
            if rec is None:
                res.bad += 1
                continue
            at, artist, title = rec
            key = hashlib.sha1(f"{norm(artist)}\x00{norm(title)}".encode()).hexdigest()[:16]
            fresh = con.execute("INSERT OR IGNORE INTO plays_imported (user_id, played_at, key) VALUES (?,?,?)",
                                (user_id, at, key)).rowcount
            hit = idx.find(artist, title)
            if not fresh or _already_played(con, user_id, at, artist, title, idx, hit[0] if hit else None):
                res.skipped += 1
                continue
            if hit:
                ref, dur = hit
                res.matched += 1
            else:
                ref, dur = ext_ref(artist, title), None
                con.execute("INSERT OR IGNORE INTO tracks (ref, title, artist, updated_at) VALUES (?,?,?,?)",
                            (ref, title, artist, now))
            ms = dur if isinstance(dur, int) and 0 < dur <= 6 * 3600_000 else EST_MS
            added = con.execute("INSERT OR IGNORE INTO plays (user_id, ref, artist, context, played_at, listened_ms)"
                                " VALUES (?,?,?,?,?,?)", (user_id, ref, artist, "import", at, ms)).rowcount
            if added:
                res.added += 1
            else:
                res.skipped += 1
