"""Публичные заметки сборок. Источник — проверенный вручную реестр, не git log."""
from __future__ import annotations

import argparse
import json
import re
from functools import lru_cache
from pathlib import Path


REGISTRY = Path(__file__).with_name("release-notes.json")
VERSION_NOTES = Path(__file__).with_name("release-notes")
_KIND_TITLES = {
    "ru": {"added": "Добавлено", "fixed": "Исправлено", "changed": "Изменено", "removed": "Удалено"},
    "en": {"added": "Added", "fixed": "Fixed", "changed": "Changed", "removed": "Removed"},
}
_EMPTY_BODY = "К этому выпуску нет отдельного списка изменений."
_MOBILE_PLATFORMS = ("ios", "android")
_PLATFORMS = (*_MOBILE_PLATFORMS, "windows")
_VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")


@lru_cache(maxsize=1)
def _load():
    try:
        return json.loads(REGISTRY.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def _body(lang: str, *groups) -> str:
    """Объединяем по разделу, а не по готовым телам, чтобы заголовки не повторялись."""
    text = []
    for key, title in _KIND_TITLES[lang].items():
        lines = []
        for group in groups:
            items = group.get(key) if isinstance(group, dict) else None
            if isinstance(items, list):
                lines.extend(item.strip() for item in items if isinstance(item, str) and item.strip()
                             and "\n" not in item and "\r" not in item)
        if lines:
            text.append(f"{title}:\n" + "\n".join(f"- {line}" for line in lines))
    return "\n\n".join(text)


def _language(scope: object, lang: str):
    return scope.get(lang) if isinstance(scope, dict) else None


def _valid_tag(platform: str, version: str, tag: str) -> bool:
    if platform in _MOBILE_PLATFORMS:
        return re.fullmatch(rf"{platform}-build-[1-9]\d{{0,8}}", tag) is not None
    if platform == "windows" and _VERSION.fullmatch(version):
        return re.fullmatch(rf"windows-v{re.escape(version)}(?:\+[1-9]\d{{0,8}})?", tag) is not None
    return False


def _version_notes(platform: str, version: str, *, allow_legacy_shared: bool) -> dict[str, str] | None:
    """v1 — общий текст; v2 — общий блок плюс только блок запрошенной платформы."""
    if not _VERSION.fullmatch(version):
        return None
    try:
        data = json.loads((VERSION_NOTES / f"{version}.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(data, dict) or type(data.get("schema_version")) is not int:
        return None
    platforms = data.get("platforms")
    notes = data.get("notes")
    if data.get("version") != version or not isinstance(platforms, list) or platform not in platforms:
        return None
    if not isinstance(notes, dict):
        return None
    schema = data["schema_version"]
    if schema == 1 and allow_legacy_shared:
        return {lang: body for lang in _KIND_TITLES if (body := _body(lang, notes.get(lang)))}
    if schema == 2:
        common, own = notes.get("common"), notes.get(platform)
        if not isinstance(common, dict) and not isinstance(own, dict):
            return None
        return {lang: body for lang in _KIND_TITLES
                if (body := _body(lang, _language(common, lang), _language(own, lang)))}
    return None


def curated_notes(platform: str, version: str, tag: str, *, allow_legacy_shared: bool = True) -> dict[str, str] | None:
    """Точная запись тега, включая пустую, главнее любого файла версии.

    None — записи нет, {} — запись есть, но текста нет. Сервер Windows ранее читал старые
    общие v1-файлы только через GitHub и не должен заменять ими сохранённые заметки.
    """
    if not _valid_tag(platform, version, tag):
        return None
    data = _load()
    if isinstance(data, dict) and type(data.get("schema_version")) is int and data["schema_version"] == 1:
        versions = data.get("versions")
        version_entry = versions.get(version) if isinstance(versions, dict) else None
        entry = version_entry.get(platform) if isinstance(version_entry, dict) else None
        if isinstance(entry, dict) and entry.get("tag") == tag:
            notes = entry.get("notes")
            return {lang: body for lang in _KIND_TITLES if (body := _body(lang, _language(notes, lang)))}
    return _version_notes(platform, version, allow_legacy_shared=allow_legacy_shared)


def legacy_git_notes(text: str, platform: str, version: str, build: int | None) -> bool:
    """Убираем узнаваемую старую обёртку workflow с плоским git log, не ручные заметки."""
    if build is None or platform not in _MOBILE_PLATFORMS:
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
    parser = argparse.ArgumentParser(description="Сформировать публичные заметки сборки")
    parser.add_argument("platform", choices=_PLATFORMS)
    parser.add_argument("version")
    parser.add_argument("tag")
    args = parser.parse_args()
    print(github_body(args.platform, args.version, args.tag))
