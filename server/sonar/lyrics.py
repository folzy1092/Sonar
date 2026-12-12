"""Свои тексты на трек и «треки без текста» (docs/PACK_1.md §5, docs/TITLE_SPLIT.md «Админка»).

Свой текст (`lyrics_overrides`) владелец прикрепляет в админке — всем или только себе; клиенты спрашивают его до lrclib
→ Genius (`GET /api/lyrics/<ref>`). Промахи клиентов (`POST /api/lyrics/misses`, без пользователя) копятся в
`lyrics_misses` — из них и из `plays` админка собирает «популярное без текста». Правила разбора перезаливов
(`GET /api/lyrics/rules`) — тот же формат, что `updates/lyrics-rules.json`, хранятся в kv и правятся в админке.
Таблицы — `db.py` (`lyrics_overrides`, `lyrics_misses`, DB.md). Разбор LRC — то же правило, что у клиентов (`docs/LYRICS.md`): `[mm:ss.xx]`, несколько таймкодов на строку, `[offset:]`.
"""
from __future__ import annotations

import json
import re
import sqlite3
from dataclasses import dataclass, field

from .db import kv_get, kv_set, now_ms, tx
from .track_meta import track_titles

MAX_BYTES = 256 * 1024
REF_RE = re.compile(r"^[a-z]{2,6}:[^\s/]{1,190}$")
# локальные файлы ПК: текст никто, кроме владельца файла, не увидит, а название может быть личным
LOCAL = "local:"
TEXT_MAX = 300
MISSES_MAX = 50
RULES_KEY = "lyrics_rules"
# Как в updates/lyrics-rules.json (файл у клиентов остаётся запасным).
DEFAULT_RULES = {"dash_artists": ["cowboyclicker"], "reuploaders": [], "authors": [], "pairs": {}, "ignore": []}

# как у клиентов (windows/src-tauri/src/lyrics/mod.rs): любая длина дробной части, пробелы между метками
TIME_TAG = re.compile(r"\[(\d+):(\d+)(?:[.:](\d+))?\]\s*")
OFFSET_TAG = re.compile(r"^\[offset:\s*([+-]?\d+)\s*\]$", re.I)
# метаданные LRC: [ar:], [ti:], [tool:], [id:], [re:]… — клиенты их пропускают
META_TAG = re.compile(r"^\[[A-Za-z#][\w#-]*:[^\]]*\]$")
# любой остаток таймкода в тексте строки: `[mm:ss.xxx]` и `<mm:ss.xx>` (слова enhanced-LRC и мусор вроде [00:00.000])
STRAY_TAG = re.compile(r"\[\d+:\d+(?:[.:]\d+)?\]|<\d+:\d+(?:[.:]\d+)?>")
SPACE_RUN = re.compile(r"\s{2,}")
SPACE_BEFORE_COMMA = re.compile(r"\s+,")


class LyricsError(ValueError):
    """Ошибка для владельца — по-русски, без стека."""


def strip_timecodes(s: str) -> str:
    """Текст для показа без таймкодов: вырезает `[mm:ss.xxx]` и `<mm:ss.xx>`, схлопывает пробелы, убирает пробел
    перед запятой. Тот же порядок, что `strip_timecodes` на ПК (`windows/src-tauri/src/lyrics/mod.rs`) — **менять в
    обоих местах** (и на iOS, Android). Сервер слова не считает, ему нужен только чистый текст строки."""
    t = SPACE_RUN.sub(" ", STRAY_TAG.sub("", s))
    return SPACE_BEFORE_COMMA.sub(",", t).strip()


def valid_ref(ref: str) -> bool:
    return isinstance(ref, str) and bool(REF_RE.match(ref)) and not ref.startswith(LOCAL)


# ---- разбор LRC ----

@dataclass
class Parsed:
    synced: bool
    lines: list[tuple[float | None, str]] = field(default_factory=list)   # (секунды или None, текст)
    errors: list[tuple[int, str]] = field(default_factory=list)           # не сохранить: (номер строки с 1, что не так)
    warnings: list[tuple[int, str]] = field(default_factory=list)         # клиент пропустит: показать в предпросмотре
    offset_ms: int = 0


def parse(text: str) -> Parsed:
    """LRC или обычный текст → строки для предпросмотра. Есть хоть один таймкод — синхронный. Правило — клиентское:
    строки без таймкода клиент молча пропускает (здесь — предупреждение построчно), сохранить нельзя, только если
    строк с таймкодом нет вовсе."""
    raw = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    synced = any(TIME_TAG.match(x.strip()) for x in raw)
    out = Parsed(synced=synced)
    if not synced:
        out.lines = [(None, strip_timecodes(x)) for x in raw]
        while out.lines and not out.lines[-1][1]:
            out.lines.pop()
        return out
    shift = 0.0
    timed: list[tuple[float, str]] = []
    for n, line in enumerate(raw, 1):
        s = line.strip()
        if not s:
            continue
        m = OFFSET_TAG.match(s)
        if m:
            out.offset_ms = int(m.group(1))
            shift = out.offset_ms / 1000   # положительный offset — текст раньше
            continue
        if META_TAG.match(s):
            continue
        stamps = []
        rest = s
        while True:
            t = TIME_TAG.match(rest)
            if not t:
                break
            frac = t.group(3) or "0"
            stamps.append(int(t.group(1)) * 60 + int(t.group(2)) + int(frac) / (10 ** len(frac)))
            rest = rest[t.end():]
        if not stamps:
            out.warnings.append((n, "без таймкода — клиент пропустит строку"))
            continue
        for at in stamps:
            timed.append((max(0.0, at - shift), strip_timecodes(rest)))
    timed.sort(key=lambda x: x[0])
    out.lines = [(round(a, 2), t) for a, t in timed]
    if not out.lines:
        out.errors.append((1, "ни одной строки с таймкодом"))
    return out


def read_upload(data: bytes, name: str) -> str:
    """Файл `.lrc` / `.txt` до 256 КБ, только текст UTF-8 — иначе понятный отказ."""
    if not name.lower().endswith((".lrc", ".txt")):
        raise LyricsError("Нужен файл .lrc или .txt")
    if len(data) > MAX_BYTES:
        raise LyricsError("Файл больше 256 КБ")
    try:
        text = data.decode("utf-8-sig")
    except UnicodeDecodeError:
        raise LyricsError("Файл не в UTF-8 — сохрани его как UTF-8") from None
    if "\x00" in text or any(ord(c) < 32 and c not in "\n\r\t" for c in text):
        raise LyricsError("Это не текстовый файл")
    if not text.strip():
        raise LyricsError("Файл пустой")
    return text


def clean_text(text: str) -> str:
    text = (text or "").replace("\r\n", "\n").strip()
    if not text:
        raise LyricsError("Текст пустой")
    if len(text.encode("utf-8")) > MAX_BYTES:
        raise LyricsError("Текст больше 256 КБ")
    return text


# ---- свой текст ----

def set_override(con: sqlite3.Connection, ref: str, scope: str, text: str, source: str, who: str,
                 now: int | None = None) -> Parsed:
    if not valid_ref(ref):
        raise LyricsError("Неверная ссылка на трек")
    text = clean_text(text)
    p = parse(text)
    if p.errors:
        raise LyricsError(f"Не разобрать строку {p.errors[0][0]}: {p.errors[0][1]}")
    with tx(con):
        con.execute("INSERT INTO lyrics_overrides (ref, scope, synced, text, source, set_by, set_at) VALUES (?,?,?,?,?,?,?)"
                    " ON CONFLICT(ref, scope) DO UPDATE SET synced = excluded.synced, text = excluded.text,"
                    " source = excluded.source, set_by = excluded.set_by, set_at = excluded.set_at",
                    (ref, scope, int(p.synced), text, source[:64], who[:64], now or now_ms()))
        if scope == "all":
            con.execute("DELETE FROM lyrics_misses WHERE ref = ?", (ref,))   # текст есть — из «без текста» вон
    return p


def remove_override(con: sqlite3.Connection, ref: str, scope: str) -> bool:
    return con.execute("DELETE FROM lyrics_overrides WHERE ref = ? AND scope = ?", (ref, scope)).rowcount > 0


def overrides(con: sqlite3.Connection, ref: str) -> list[dict]:
    return [dict(r) for r in con.execute(
        "SELECT o.*, u.username FROM lyrics_overrides o LEFT JOIN users u ON u.id = o.scope WHERE o.ref = ?"
        " ORDER BY o.scope = 'all' DESC, o.set_at DESC", (ref,))]


def for_user(con: sqlite3.Connection, ref: str, user_id: str) -> dict | None:
    """Текст для пользователя: свой (только ему) важнее общего. Нет — None (клиент ищет как обычно)."""
    r = con.execute("SELECT synced, text, set_at FROM lyrics_overrides WHERE ref = ? AND scope IN ('all', ?)"
                    " ORDER BY scope = 'all' LIMIT 1", (ref, user_id)).fetchone()
    if r is None:
        return None
    text = r["text"]
    if not r["synced"]:   # обычный текст клиенты показывают как есть — таймкодов в нём быть не должно
        text = "\n".join(strip_timecodes(x) for x in text.split("\n"))
    return {"ref": ref, "synced": bool(r["synced"]), "text": text, "source": "sonar", "updated_at": r["set_at"]}


# ---- промахи клиентов ----

def _short(v) -> str | None:
    return v.strip()[:TEXT_MAX] if isinstance(v, str) and v.strip() else None


def add_misses(con: sqlite3.Connection, items, now: int | None = None) -> int:
    """Пачка «текст не нашёлся»: ref, исполнитель, название. Кто прислал — не храним."""
    if not isinstance(items, list):
        raise LyricsError("Нужно поле misses — список")
    now = now or now_ms()
    n = 0
    with tx(con):
        for it in items[:MISSES_MAX]:
            if not isinstance(it, dict) or not valid_ref(it.get("ref")):
                continue
            n += con.execute(
                "INSERT INTO lyrics_misses (ref, artist, title, count, first_at, last_at) VALUES (?,?,?,1,?,?)"
                " ON CONFLICT(ref) DO UPDATE SET count = count + 1, last_at = excluded.last_at,"
                " artist = COALESCE(excluded.artist, artist), title = COALESCE(excluded.title, title)",
                (it["ref"], _short(it.get("artist")), _short(it.get("title")), now, now)).rowcount
    return n


def set_ignored(con: sqlite3.Connection, ref: str, on: bool) -> None:
    con.execute("UPDATE lyrics_misses SET ignored = ? WHERE ref = ?", (int(on), ref))


def misses(con: sqlite3.Connection, ignored: bool = False, page: int = 1, per: int = 25) -> tuple[list[dict], int]:
    total = con.execute("SELECT COUNT(*) FROM lyrics_misses WHERE ignored = ?", (int(ignored),)).fetchone()[0]
    rows = [dict(r) for r in con.execute(
        "SELECT * FROM lyrics_misses WHERE ignored = ? ORDER BY last_at DESC LIMIT ? OFFSET ?",
        (int(ignored), per, (page - 1) * per))]
    return rows, total


# ---- где брать треки ----

def status_of(con: sqlite3.Connection, refs: list[str], user_id: str | None = None) -> dict[str, str]:
    """ref → «own» (свой текст: общий или этого пользователя) · «miss» (клиенты не нашли) · «unknown»."""
    out = {r: "unknown" for r in refs}
    if not refs:
        return out
    marks = ",".join("?" * len(refs))
    for r in con.execute(f"SELECT ref FROM lyrics_misses WHERE ref IN ({marks})", refs):
        out[r["ref"]] = "miss"
    scopes = ("all", user_id) if user_id else ("all", "all")
    for r in con.execute(f"SELECT ref FROM lyrics_overrides WHERE ref IN ({marks}) AND scope IN (?, ?)",
                         (*refs, *scopes)):
        out[r["ref"]] = "own"
    return out


def popular(con: sqlite3.Connection, days: int, now: int | None = None, n: int = 50,
            only_missing: bool = True) -> list[dict]:
    """Популярное по прослушиваниям всех за N дней: сколько раз и сколько человек, есть ли текст.
    `only_missing` — только без своего общего текста (промах клиентов или ещё неизвестно)."""
    now = now or now_ms()
    rows = [dict(r) for r in con.execute(
        "SELECT ref, MAX(artist) AS artist, COUNT(*) AS plays, COUNT(DISTINCT user_id) AS users FROM plays"
        " WHERE played_at >= ? GROUP BY ref ORDER BY users DESC, plays DESC LIMIT ?", (now - days * 86_400_000, n * 3))]
    # local: и ext: (импорт истории) клиенты в lrclib не ищут — текст им не нужен
    rows = [r for r in rows if not r["ref"].startswith((LOCAL, "ext:"))]
    st = status_of(con, [r["ref"] for r in rows])
    ignored = {r["ref"] for r in con.execute("SELECT ref FROM lyrics_misses WHERE ignored = 1")} | set(rules(con)["ignore"])
    out = []
    for r in rows:
        r["lyrics"] = st[r["ref"]]
        if only_missing and (r["lyrics"] == "own" or r["ref"] in ignored):
            continue
        out.append(r)
    out = out[:n]
    _titles(con, out)
    return out


def user_tracks(con: sqlite3.Connection, user_id: str, n: int = 50) -> list[dict]:
    """Топ треков пользователя по прослушиваниям с отметкой «текст есть / нет / свой» (карточка «Его треки»)."""
    rows = [dict(r) for r in con.execute(
        "SELECT ref, MAX(artist) AS artist, COUNT(*) AS plays FROM plays WHERE user_id = ? AND ref NOT LIKE 'local:%'"
        " AND ref NOT LIKE 'ext:%'"
        " GROUP BY ref ORDER BY plays DESC LIMIT ?", (user_id, n))]
    st = status_of(con, [r["ref"] for r in rows], user_id)
    for r in rows:
        r["lyrics"] = st[r["ref"]]
    _titles(con, rows)
    return rows


def _titles(con: sqlite3.Connection, rows: list[dict]) -> None:
    refs = [r["ref"] for r in rows]
    names = track_titles(con, refs)
    marks = ",".join("?" * len(refs)) or "''"
    misses_ = {m["ref"]: m for m in con.execute(f"SELECT ref, artist, title FROM lyrics_misses WHERE ref IN ({marks})", refs)}
    for r in rows:
        miss = misses_.get(r["ref"])
        title, artist = names.get(r["ref"], (None, None))
        r["title"] = title or (miss["title"] if miss else None) or r["ref"]
        r["artist"] = r.get("artist") or artist or (miss["artist"] if miss else None)


def meta(con: sqlite3.Connection, ref: str) -> tuple[str | None, str | None]:
    """Название и исполнитель трека для карточки — из всего, что сервер знает."""
    rows = [{"ref": ref, "artist": None}]
    _titles(con, rows)
    title = rows[0]["title"] if rows[0]["title"] != ref else None
    if rows[0]["artist"] is None:
        r = con.execute("SELECT artist FROM plays WHERE ref = ? AND artist != '' LIMIT 1", (ref,)).fetchone()
        rows[0]["artist"] = r["artist"] if r else None
    return title, rows[0]["artist"]


# ---- правила разбора перезаливов ----

def _names(v) -> list[str]:
    if not isinstance(v, list):
        return []
    seen, out = set(), []
    for x in v:
        if isinstance(x, str) and x.strip() and x.strip().lower() not in seen:
            seen.add(x.strip().lower())
            out.append(x.strip()[:100])
    return out


def rules(con: sqlite3.Connection) -> dict:
    try:
        stored = json.loads(kv_get(con, RULES_KEY) or "null")
    except ValueError:
        stored = None
    r = stored if isinstance(stored, dict) else DEFAULT_RULES
    pairs = r.get("pairs") if isinstance(r.get("pairs"), dict) else {}
    return {"dash_artists": _names(r.get("dash_artists")), "reuploaders": _names(r.get("reuploaders")),
            "authors": _names(r.get("authors")),
            "pairs": {k: v for k, v in pairs.items() if valid_ref(k) and isinstance(v, dict)},
            "ignore": [x for x in _names(r.get("ignore")) if valid_ref(x)]}


def save_rules(con: sqlite3.Connection, r: dict) -> None:
    kv_set(con, RULES_KEY, json.dumps(r, ensure_ascii=False))


def split_names(text: str) -> list[str]:
    """«Несколько через запятую или с новой строки» (TITLE_SPLIT «Словарь»)."""
    return _names(re.split(r"[,\n]", text or ""))


def set_pair(con: sqlite3.Connection, ref: str, artist: str, title: str, display: bool = True) -> None:
    """«Это перезалив»: искать текст этого трека только по паре исполнитель — название. `display` — ещё и показывать
    трек под этой парой (плеер и текст: «залил …», `lyrics.reupload_display` у клиентов)."""
    r = rules(con)
    artist, title = (artist or "").strip()[:TEXT_MAX], (title or "").strip()[:TEXT_MAX]
    if artist and title:
        r["pairs"][ref] = {"artist": artist, "title": title, "display": bool(display)}
    else:
        r["pairs"].pop(ref, None)
    save_rules(con, r)


def set_instrumental(con: sqlite3.Connection, ref: str, on: bool) -> None:
    """Инструментал — клиенты не ищут текст вовсе (`ignore` в правилах)."""
    r = rules(con)
    r["ignore"] = [x for x in r["ignore"] if x != ref] + ([ref] if on else [])
    save_rules(con, r)
    if on:   # текста нет и не будет — из «Треков без текста» вон
        set_ignored(con, ref, True)


# ---- lrclib по ID ----

LRCLIB = "https://lrclib.net/api/get/{id}"


def from_lrclib(body: dict) -> tuple[str, str]:
    """Ответ lrclib `/api/get/<id>` → (текст, что взяли). Синхронный важнее обычного."""
    synced, plain = body.get("syncedLyrics"), body.get("plainLyrics")
    if isinstance(synced, str) and synced.strip():
        return synced, "synced"
    if isinstance(plain, str) and plain.strip():
        return plain, "plain"
    if body.get("instrumental"):
        raise LyricsError("На lrclib этот трек отмечен как инструментал")
    raise LyricsError("У этого трека на lrclib нет текста")


async def fetch_lrclib(lrclib_id: str) -> str:
    if not lrclib_id.isdigit() or len(lrclib_id) > 12:
        raise LyricsError("ID на lrclib — число")
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=10),
                                         headers={"User-Agent": "Sonar (try-sonar.ru)"}) as s:
            async with s.get(LRCLIB.format(id=lrclib_id)) as r:
                if r.status == 404:
                    raise LyricsError("На lrclib нет трека с таким ID")
                if r.status != 200:
                    raise LyricsError(f"lrclib ответил {r.status}")
                body = await r.json(content_type=None)
    except (aiohttp.ClientError, TimeoutError):
        raise LyricsError("lrclib не ответил") from None
    except ValueError:
        raise LyricsError("lrclib прислал непонятное") from None
    if not isinstance(body, dict):
        raise LyricsError("lrclib прислал непонятное")
    return from_lrclib(body)[0]
