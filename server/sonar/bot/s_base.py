"""Общие помощники экранов бота: кнопка «Назад», даты, объявление, подписи платформ. Остальное — `s_*.py`, всё вместе — `screens.py`."""
from __future__ import annotations

from datetime import datetime, timezone

from ..config import Settings
from .emoji import e, h
from .ui import Btn, Screen, code, quote   # noqa: F401  (Screen, code, e — для тех, кто берёт их из screens)

MONTHS = ["января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"]
DAYS = ["воскресенье", "понедельник", "вторник", "среду", "четверг", "пятницу", "субботу"]
PERIODS = {"day": ("День", 1), "week": ("Неделя", 7), "month": ("Месяц", 30), "half": ("Полгода", 182), "year": ("Год", 365)}
PLATFORMS = {"windows": "Windows", "macos": "macOS", "ios": "iOS", "android": "Android"}


def back(cb: str) -> Btn:
    return Btn("Назад", "back", cb)


def date_ru(ms: int) -> str:
    d = datetime.fromtimestamp(ms / 1000, tz=timezone.utc)
    return f"{d.day} {MONTHS[d.month - 1]} {d.year}"


def notice(s: Settings | None) -> str:
    """Объявление из админки (Настройки → Тексты бота) цитатой; пусто — ничего."""
    return "\n" + quote(h(s.bot_notice)) if s and s.bot_notice.strip() else ""


BUILD_PLATFORMS = {"windows": ("Windows", "logo_windows"), "ios": ("iPhone", "logo_apple"), "android": ("Android", "logo_android"),
                   "macos": ("macOS", "logo_apple")}
