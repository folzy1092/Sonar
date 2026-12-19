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


def _version_document(version: str) -> dict | None:
    if not _VERSION.fullmatch(version):
        return None
    try:
        data = json.loads((VERSION_NOTES / f"{version}.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if (not isinstance(data, dict) or type(data.get("schema_version")) is not int
            or data.get("version") != version or not isinstance(data.get("platforms"), list)
            or not isinstance(data.get("notes"), dict)):
        return None
    return data


def _version_notes(data: dict, platform: str, *, allow_legacy_shared: bool) -> dict[str, str] | None:
    """v1 — общий текст; v2 — общий блок плюс только блок запрошенной платформы."""
    if platform not in data["platforms"]:
        return None
    notes = data["notes"]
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


# Known explicit prefixes in old mixed CI cards. Do not infer platform from an
# arbitrary mention inside a manual note ("sync between iPhone and Windows").
_OLD_SCOPE = {
    "windows": ("На ПК ", "On Windows, ", "Windows: ", "ПК: "),
    "ios": ("На iPhone ", "On iPhone, ", "iPhone: ", "iOS: "),
    "android": ("На Android ", "On Android, ", "Android: "),
}
_OLD_HOME = {
    "Главная приветствует тебя по местному времени устройства. На ПК ": (
        "Главная приветствует тебя по местному времени устройства.", "windows"),
    "Home greets you using your device’s local time. On Windows, ": (
        "Home greets you using your device’s local time.", "windows"),
}
_OLD_MIX = {
    "В Sonar Mix на телефоне можно выбрать, сколько нового слушать, а также язык и жанр треков.":
        "В Sonar Mix можно настроить, сколько новой музыки включать, а также выбрать язык и жанр треков.",
    "On your phone, Sonar Mix now lets you choose how much new music to hear, plus the language and genre of tracks.":
        "In Sonar Mix, you can choose how much new music to hear and set the language and genre of tracks.",
}
_BULLET = re.compile(r"^(\s*[-–—•*]\s+)(.+)$")


def private_notes(platform: str, version: str, tag: str, raw: dict[str, str]) -> dict[str, str]:
    """Retire foreign list items from legacy mixed cards; keep build-specific author notes."""
    if not _valid_tag(platform, version, tag):
        return raw
    data = _version_document(version)
    if data is None or (scoped := _version_notes(data, platform, allow_legacy_shared=False)) is None:
        return raw
    others = [_version_notes(data, p, allow_legacy_shared=False) or {} for p in _PLATFORMS if p != platform]
    prefixes = tuple(prefix for p, spellings in _OLD_SCOPE.items() if p != platform for prefix in spellings)
    headers = {title + ":" for kinds in _KIND_TITLES.values() for title in kinds.values()}

    def bullets(card: str) -> set[str]:
        return {m[2] for line in card.splitlines() if (m := _BULLET.fullmatch(line))}

    result = dict(raw)
    for lang, text in raw.items():
        own_items = bullets(scoped.get(lang, ""))
        foreign = set().union(*(bullets(card.get(lang, "")) for card in others)) - own_items
        lines = []
        changed = False
        for line in text.splitlines():
            item = _BULLET.fullmatch(line)
            if item:
                words = item[2]
                if words.startswith(prefixes) or words in foreign:
                    changed = True
                    continue
                if platform == "windows" and version == "1.2.0" and words in _OLD_MIX:
                    line = item[1] + _OLD_MIX[words]
                    changed = True
                for starts, (common, target) in _OLD_HOME.items():
                    if platform != target and words.startswith(starts):
                        line = item[1] + common
                        changed = True
                        break
            lines.append(line)
        if changed:
            # Drop dangling section headings, preserve any unscoped handwritten content.
            kept = []
            has_body = False
            for line in reversed(lines):
                if line.strip() in headers:
                    if has_body:
                        kept.append(line)
                    has_body = False
                else:
                    kept.append(line)
                    has_body |= bool(line.strip())
            cleaned = re.sub(r"\n{3,}", "\n\n", "\n".join(reversed(kept))).strip()
            if cleaned:
                result[lang] = cleaned
            else:
                result[lang] = (curated_notes(platform, version, tag, allow_legacy_shared=False) or {}).get(lang, "")
    return result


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
    data = _version_document(version)
    return _version_notes(data, platform, allow_legacy_shared=allow_legacy_shared) if data else None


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
