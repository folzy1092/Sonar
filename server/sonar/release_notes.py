"""Публичные заметки мобильных сборок. Источник — проверенный вручную реестр, не git log."""
from __future__ import annotations

import argparse
import json
import re
from functools import lru_cache
from pathlib import Path


REGISTRY = Path(__file__).with_name("release-notes.json")
_KIND_TITLES = {
    "ru": {"added": "Добавлено", "fixed": "Исправлено", "changed": "Изменено", "removed": "Удалено"},
    "en": {"added": "Added", "fixed": "Fixed", "changed": "Changed", "removed": "Removed"},
}
_EMPTY_BODY = "К этому выпуску нет отдельного списка изменений."
_PLATFORMS = ("ios", "android")


@lru_cache(maxsize=1)
def _load():
    try:
        return json.loads(REGISTRY.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def _body(groups, lang):
    if not isinstance(groups, dict):
        return ""
    text = []
    for key, title in _KIND_TITLES[lang].items():
        items = groups.get(key)
        if not isinstance(items, list):
            continue
        lines = [item.strip() for item in items if isinstance(item, str) and item.strip() and "\n" not in item and "\r" not in item]
        if lines:
            text.append(f"{title}:\n" + "\n".join(f"- {line}" for line in lines))
    return "\n\n".join(text)


def curated_notes(platform: str, version: str, tag: str) -> dict[str, str] | None:
    """None — запись не связана с этой сборкой; {} — у неё явно нет заметок."""
    if platform not in _PLATFORMS or not re.fullmatch(rf"{platform}-build-[1-9]\d{{0,8}}", tag):
        return None
    data = _load()
    if not isinstance(data, dict) or type(data.get("schema_version")) is not int or data["schema_version"] != 1:
        return None
    versions = data.get("versions")
    version_entry = versions.get(version) if isinstance(versions, dict) else None
    entry = version_entry.get(platform) if isinstance(version_entry, dict) else None
    if not isinstance(entry, dict) or entry.get("tag") != tag:
        return None
    notes = entry.get("notes")
    if not isinstance(notes, dict):
        return {}
    return {lang: body for lang in _KIND_TITLES if (body := _body(notes.get(lang), lang))}


def legacy_git_notes(text: str, platform: str, version: str, build: int | None) -> bool:
    """Убираем узнаваемую старую обёртку workflow с плоским git log, не ручные заметки."""
    if build is None or platform not in _PLATFORMS:
        return False
    if platform == "ios":
        title = f"Sonar {version} ({build}) для iPhone. Ставится через ESign / Feather своей парой P12 + mobileprovision;"
        next_line = "дальше Sonar обновляется сам (Профиль → Автообновление)."
    else:
        title = f"Sonar {version} ({build}) для Android. Скачай APK и поставь (разреши установку из этого источника);"
        next_line = "дальше Sonar обновляется сам."
    lines = text.strip().splitlines()
    return len(lines) >= 4 and lines[:3] == [title, next_line, ""] and all(line.startswith("- ") for line in lines[3:])


def github_body(platform: str, version: str, tag: str) -> str:
    """Будущий GitHub Release: нет подготовленного текста — только нейтральная строка."""
    notes = curated_notes(platform, version, tag) or {}
    return notes.get("ru") or notes.get("en") or _EMPTY_BODY


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Сформировать публичные заметки мобильной сборки")
    parser.add_argument("platform", choices=_PLATFORMS)
    parser.add_argument("version")
    parser.add_argument("tag")
    args = parser.parse_args()
    print(github_body(args.platform, args.version, args.tag))
