"""Перевод и транслитерация текстов песен (PACK_2 §3, API.md «Тексты»): один запрос Groq на весь текст — строки
пронумерованы, ответ — JSON по номерам (как `lyrics_translate.py` селфбота). Русский текст на русский не переводится,
пустые строки и заголовки вроде «[Припев]» не отправляются. Транслитерация — только для CJK, каны, хангыля, арабского
и кириллицы, когда язык читателя не русский и не украинский.

Кэш — `lyrics_translations` по хэшу нормализованного текста (у ремикса тот же текст — тот же перевод) и языку; новых
переводов (не из кэша) — не больше `DAILY_NEW` в сутки на пользователя (`lyrics_translate_usage`).
"""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import time
from typing import Awaitable, Callable

from . import llm

LANGS = {"ru": "Russian", "en": "English", "uk": "Ukrainian", "es": "Spanish", "de": "German", "pl": "Polish"}
LINES_MAX = 200
LINE_MAX = 300
DAILY_NEW = 30

_SECTION = re.compile(r"^\s*[\[(][^\])]{0,40}[\])]\s*$")
_SPACES = re.compile(r"\s+")

Chat = Callable[[list[dict]], Awaitable[str]]


class TranslateError(Exception):
    """Ошибка запроса — `400 bad_translate`."""


class TranslateLimit(Exception):
    """Новых переводов за сутки больше `DAILY_NEW` — `429 translate_limit`."""


def normalize(lines: list[str]) -> str:
    return "\n".join(_SPACES.sub(" ", x).strip().lower() for x in lines)


def text_hash(lines: list[str]) -> str:
    return hashlib.sha256(normalize(lines).encode("utf-8")).hexdigest()[:32]


def script(line: str) -> str:
    """Письменность строки по большинству букв: latin · cyrillic · cjk · hangul · arabic · other ('' — букв нет)."""
    counts = {"latin": 0, "cyrillic": 0, "cjk": 0, "hangul": 0, "arabic": 0, "other": 0}
    for ch in line:
        o = ord(ch)
        if not ch.isalpha():
            continue
        if o < 0x250:
            counts["latin"] += 1
        elif 0x400 <= o <= 0x52F:
            counts["cyrillic"] += 1
        elif 0x3040 <= o <= 0x30FF or 0x3400 <= o <= 0x9FFF or 0xF900 <= o <= 0xFAFF:
            counts["cjk"] += 1
        elif 0xAC00 <= o <= 0xD7AF or 0x1100 <= o <= 0x11FF or 0x3130 <= o <= 0x318F:
            counts["hangul"] += 1
        elif 0x600 <= o <= 0x6FF or 0x750 <= o <= 0x77F:
            counts["arabic"] += 1
        else:
            counts["other"] += 1
    best = max(counts, key=lambda k: counts[k])
    return best if counts[best] else ""


def is_russian(line: str) -> bool:
    """Кириллица без букв, которых в русском нет (і ї є ґ ў)."""
    return script(line) == "cyrillic" and not re.search(r"[іїєґўІЇЄҐЎ]", line)


def wants_translit(line: str, lang: str) -> bool:
    s = script(line)
    return s in ("cjk", "hangul", "arabic") or (s == "cyrillic" and lang not in ("ru", "uk"))


def plan(lines: list[str], lang: str) -> list[int]:
    """Какие строки отправить: не пустые, не заголовки частей, не русские при переводе на русский."""
    out = []
    for i, line in enumerate(lines):
        text = line.strip()
        if not text or _SECTION.match(text) or not script(text):
            continue
        if lang == "ru" and is_russian(text):
            continue
        out.append(i)
    return out


def prompt(lines: list[str], idx: list[int], lang: str) -> list[dict]:
    need = [n + 1 for n, i in enumerate(idx) if wants_translit(lines[i], lang)]
    numbered = "\n".join(f"{n + 1}. {lines[i].strip()}" for n, i in enumerate(idx))
    rule = (f"For lines {need} also give a Latin-letter transliteration of the ORIGINAL line in \"translit\" "
            "(romaji, Revised Romanization, standard Arabic/Cyrillic romanization). For other lines \"translit\" is null."
            if need else "\"translit\" is always null.")
    system = (f"You translate song lyrics into {LANGS[lang]}. Translate every numbered line on its own, keep the meaning and "
              "the mood, no explanations, no notes. Lines already in the target language: repeat them as is. "
              f"{rule} Answer with JSON only: {{\"lines\": [{{\"n\": 1, \"tr\": \"…\", \"translit\": \"…\" or null}}]}}.")
    return [{"role": "system", "content": system}, {"role": "user", "content": numbered}]


def parse_reply(text: str, count: int) -> list[dict]:
    """Ответ модели → `count` пар {tr, translit}; чего нет — пустая строка / null. Мусор вокруг JSON терпим."""
    m = re.search(r"\{.*\}", text, re.S)
    try:
        data = json.loads(m.group(0)) if m else {}
    except ValueError:
        data = {}
    items = data.get("lines") if isinstance(data, dict) else None
    if isinstance(data, dict) and items is None:
        # бывает и {"1": {"tr": …}} — номера ключами
        items = [{"n": k, **v} if isinstance(v, dict) else {"n": k, "tr": v} for k, v in data.items()]
    out: list[dict] = [{"tr": "", "translit": None} for _ in range(count)]
    for it in items if isinstance(items, list) else []:
        if not isinstance(it, dict):
            continue
        try:
            n = int(it.get("n")) - 1
        except (TypeError, ValueError):
            continue
        if not 0 <= n < count:
            continue
        tr = it.get("tr")
        tl = it.get("translit")
        out[n] = {"tr": tr.strip()[:LINE_MAX * 2] if isinstance(tr, str) else "",
                  "translit": tl.strip()[:LINE_MAX * 2] if isinstance(tl, str) and tl.strip() else None}
    return out


def validate(lang: str, lines: object) -> list[str]:
    if lang not in LANGS:
        raise TranslateError("Неизвестный язык")
    if not isinstance(lines, list) or not lines or len(lines) > LINES_MAX:
        raise TranslateError(f"Нужно поле lines — от 1 до {LINES_MAX} строк")
    if not all(isinstance(x, str) and len(x) <= LINE_MAX for x in lines):
        raise TranslateError(f"Строка — текст до {LINE_MAX} знаков")
    return list(lines)


def _day(now: float) -> str:
    return time.strftime("%Y-%m-%d", time.gmtime(now))


def used_today(con: sqlite3.Connection, user_id: str, now: float) -> int:
    r = con.execute("SELECT n FROM lyrics_translate_usage WHERE user_id = ? AND day = ?", (user_id, _day(now))).fetchone()
    return int(r[0]) if r else 0


async def translate(con: sqlite3.Connection, user_id: str, lines: list[str], lang: str, *,
                    chat: Chat | None = None, now: Callable[[], float] = time.time) -> dict:
    """→ `{lines: [{tr, translit}] той же длины, same: bool, cached: bool}`. `same` — переводить нечего."""
    lines = validate(lang, lines)
    h = text_hash(lines)
    row = con.execute("SELECT json FROM lyrics_translations WHERE text_hash = ? AND lang = ?", (h, lang)).fetchone()
    if row:
        items = json.loads(row[0])
        return {"lines": items, "same": not any(x["tr"] for x in items), "cached": True}
    idx = plan(lines, lang)
    if not idx:
        return {"lines": [{"tr": "", "translit": None} for _ in lines], "same": True, "cached": False}
    t = now()
    day = _day(t)
    # единица лимита занимается до запроса (иначе пачка одновременных запросов проходит вся) и возвращается при сбое
    con.execute("INSERT OR IGNORE INTO lyrics_translate_usage (user_id, day, n) VALUES (?, ?, 0)", (user_id, day))
    took = con.execute("UPDATE lyrics_translate_usage SET n = n + 1 WHERE user_id = ? AND day = ? AND n < ?",
                       (user_id, day, DAILY_NEW)).rowcount
    con.commit()
    if not took:
        raise TranslateLimit()
    try:
        reply = await (chat or (lambda m: llm.chat(m)))(prompt(lines, idx, lang))
        got = parse_reply(reply, len(idx))
        if not any(x["tr"] for x in got):
            raise llm.LlmError("Модель не перевела ни строки")
    except BaseException:
        con.execute("UPDATE lyrics_translate_usage SET n = n - 1 WHERE user_id = ? AND day = ? AND n > 0", (user_id, day))
        con.commit()
        raise
    items = [{"tr": "", "translit": None} for _ in lines]
    for n, i in enumerate(idx):
        tr = got[n]["tr"]
        # «перевод», совпавший с оригиналом, — строка уже на этом языке
        same = _SPACES.sub(" ", tr).strip().lower() == _SPACES.sub(" ", lines[i]).strip().lower()
        items[i] = {"tr": "" if same else tr, "translit": got[n]["translit"] if wants_translit(lines[i], lang) else None}
    con.execute("INSERT OR REPLACE INTO lyrics_translations (text_hash, lang, json, at) VALUES (?, ?, ?, ?)",
                (h, lang, json.dumps(items, ensure_ascii=False), int(t * 1000)))
    con.commit()
    return {"lines": items, "same": not any(x["tr"] for x in items), "cached": False}
