"""Сборки, выпущенные из админки (SERVER_PROMPT этап 7, ADMIN.md «Сборки»).

CI собирает релизы `windows-v*`, `ios-build-*` и `android-build-*` на GitHub; владелец в админке выбирает сборку, канал и описание,
и сервер сам скачивает её файлы в `data/builds/<канал>/<платформа>/<тег>/` — так не упираемся в лимит загрузки у
прокси хостера. Клиенты потом берут обновления и файлы у нас (`api/updates.py`), GitHub — запасной путь.

Безопасность: тег проверяется регуляркой, имя файла на диске — своё (`FILES`), качаем только с хостов GitHub и
токен шлём только самому GitHub, а не на CDN, куда он перенаправляет.
"""
from __future__ import annotations

import asyncio
import hashlib
import html
import json
import logging
import os
import re
import secrets
import shutil
import sqlite3
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from time import monotonic
from urllib.parse import quote, urljoin, urlsplit

import aiohttp

from . import release_notes, subs, update_keys, update_signing
from .db import kv_get, kv_set, now_ms, tx

log = logging.getLogger("sonar.builds")

REPO = "folzy1092/Sonar"
API = f"https://api.github.com/repos/{REPO}"
# Каналы от младшего к старшему: CI кладёт сборку в dev, владелец руками двигает её в beta, затем в release.
CHANNELS = ("release", "beta", "dev")
RANK = {name: i for i, name in enumerate(CHANNELS)}
FILES = update_signing.FILES
DESKTOP = frozenset({"windows", "macos"})
# Платформы, у которых сборки различаются номером сборки CI (`Build.build`), а не версией X.Y.Z: iPhone и Android.
BUILD_NUMBERED = frozenset({"ios", "android"})
# Пока ничего не выпущено из админки — постоянные адреса последней сборки на GitHub.
FALLBACK = {"windows": f"https://github.com/{REPO}/releases/download/windows-latest/Sonar-setup.exe",
            "ios": f"https://github.com/{REPO}/releases/download/ios-latest/Sonar.ipa",
            "android": f"https://github.com/{REPO}/releases/download/android-latest/Sonar.apk"}
TAG_RE = re.compile(update_signing.TAG_RE.pattern + r"\Z")
# заголовок релиза iPhone и Android: «Sonar 0.1.0 (1234)» (у Android — «… для Android», хвост не разбирается)
IOS_TITLE = re.compile(r"^Sonar (\S{1,32}) \((\d{1,9})\)")
KEEP = 3  # сборок на (платформу, канал); старше — удаляются с диском
MAX_BYTES = 200 * 1024 * 1024
SIG_MAX_BYTES = 64 * 1024
ARTIFACT_SIGNATURE = "sonar-artifact.jws"
LANGS = ("ru", "en", "uk", "es", "de", "pl")
REQUIRED_LANGS = ("ru", "en")
NOTES_MAX = 4000
MAX_REDIRECTS = 5
TIMEOUT_S = 300
# GitHub отдаёт файлы релизов через свои CDN; release-assets — новый адрес вместо objects (с 2025 года).
DOWNLOAD_HOSTS = {"github.com", "api.github.com", "objects.githubusercontent.com",
                  "release-assets.githubusercontent.com", "raw.githubusercontent.com"}
TOKEN_HOSTS = {"github.com", "api.github.com", "raw.githubusercontent.com"}
FEED_MAX_BYTES = 256 * 1024     # latest.json — десятки строк, больше — это не он
# Dev-канал Windows — лента CI прямо с GitHub (только для аккаунтов разработчиков, `api/updates.py`). У iPhone ленты нет: CI объявляет
# сборку через `POST /api/updates/ci` (с 2026-12-02 `updates/ios-update.json` не обновляется).
BETA_FEEDS = {"windows": f"https://github.com/{REPO}/releases/download/windows-latest/latest.json"}


class BuildError(Exception):
    """`code` — ключ сообщения в админке (`admin/web.py` MESSAGES)."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


_WIN_DISPLAY_VERSION = re.compile(r"(\d+\.\d+\.\d+[0-9A-Za-z.-]*)\+([0-9]{1,9})")


def windows_display_parts(version: str) -> tuple[str, int | None]:
    """Только подпись для экрана: номер сборки из +N, если он есть."""
    match = _WIN_DISPLAY_VERSION.fullmatch(version)
    return (match[1], int(match[2])) if match else (version, None)


@dataclass(frozen=True)
class Build:
    id: int
    platform: str
    channel: str
    tag: str
    version: str
    build: int | None
    notes: dict
    signature: str | None
    file: str
    size: int
    sha256: str
    published_at: int
    published_by: str
    revoked: bool
    audience: tuple[str, ...] | None = None   # id пользователей; None — все
    minimum: str | None = None                 # ниже — обновление обязательное (iPhone и Android — номер сборки, ПК — версия)
    rollout: int | None = None                 # процент людей (1…99): видят те, чья корзина `in_rollout` < процента
    on_site: bool = False                      # владелец показывает эту версию на сайте (текущая релизная — всегда)
    deep: bool = False                         # видят подписчики Sonar Deep — те, у кого Deep действует сейчас (не список на день выпуска)

    @property
    def display_version(self) -> str:
        return windows_display_parts(self.version)[0] if self.platform in DESKTOP else self.version

    @property
    def display_build(self) -> int | None:
        if self.platform in DESKTOP:
            return self.build or windows_display_parts(self.version)[1]
        return self.build

    @property
    def display_label(self) -> str:
        number = self.display_build
        return f"{self.display_version} ({number})" if number else self.display_version

    @property
    def removed(self) -> bool:
        """Файлы сборки убрала чистка (`prune`): строка и «Что нового» остались для истории, отдавать нечего (`file = ''`)."""
        return not self.file

    def display_notes(self) -> dict[str, str]:
        """Подготовленные заметки платформы поверх старых записей, не меняя базу и допуск."""
        if self.channel != "release":
            return release_notes.private_notes(self.platform, self.display_version, self.tag, self.notes)
        if self.platform in DESKTOP:
            if self.tag == f"{self.platform}-v{self.version}":
                notes = release_notes.curated_notes(self.platform, self.display_version, self.tag, allow_legacy_shared=False)
                if notes is not None:
                    return notes
            return self.notes
        if self.platform not in BUILD_NUMBERED:
            return self.notes
        if self.tag == f"{self.platform}-build-{self.build}":
            notes = release_notes.curated_notes(self.platform, self.version, self.tag)
            if notes is not None:
                return notes
        return {lang: text for lang, text in self.notes.items()
                if not release_notes.legacy_git_notes(text, self.platform, self.version, self.build)}

    def notes_for(self, lang: str) -> str:
        """Описание на языке клиента; нет такого — английское, потом русское."""
        lang = (lang or "").lower()[:2]
        notes = self.display_notes()
        return notes.get(lang) or notes.get("en") or notes.get("ru", "")

    def sections_for(self, lang: str, platform: str | None = None) -> dict[str, list[str]]:
        """Описание на языке клиента по разделам `added` / `changed` / `fixed` / `removed`; пусто — в тексте нет «Добавлено:»
        и т. п. (и коммитов CI, если `platform` не передана — см. `note_sections`)."""
        return note_sections(self.notes_for(lang), platform)


@dataclass(frozen=True)
class Plan:
    """Что качать из релиза GitHub: файл сборки, подпись (только Windows), версия."""
    platform: str
    version: str
    build: int | None
    url: str
    size: int
    sig_url: str | None


@dataclass(frozen=True)
class Candidate:
    build: Build
    origin: tuple
    plan: Plan
    envelope: str
    release: dict


def channel_of(name: str | None) -> str | None:
    """`stable` — прежнее имя релизного канала в настройках клиентов (`update.channel`)."""
    name = (name or "").strip().lower()
    if name == "stable":
        return "release"
    return name if name in CHANNELS else None


def platform_of(tag: str) -> str:
    if not TAG_RE.match(tag or ""):
        raise BuildError("bad_tag")
    return tag.split("-", 1)[0]   # TAG_RE пускает только windows-v…, macos-v…, ios-build-…, android-build-…


def allowed(url: str) -> bool:
    try:
        parts = urlsplit(url)
        return (parts.scheme == "https" and parts.hostname in DOWNLOAD_HOSTS
                and parts.port in (None, 443) and parts.username is None and parts.password is None)
    except ValueError:
        return False


def clean_notes(raw: dict[str, str]) -> dict[str, str]:
    notes = {lang: (raw.get(lang) or "").strip() for lang in LANGS}
    if any(not notes[lang] for lang in REQUIRED_LANGS):
        raise BuildError("no_notes")
    if any(len(text) > NOTES_MAX for text in notes.values()):
        raise BuildError("too_long")
    return {lang: text for lang, text in notes.items() if text}


# ---- «Что нового» по разделам: пост владельца → added / changed / fixed ----
# Названия разделов — как у клиентов (windows/src/lib/update-core.ts `sectionKind`, ios `WhatsNew`), плюс «Improved».
_SECTION_NAMES = {
    "added": ("добавлено", "добавлен", "новое", "новые функции", "новинки", "added", "new", "feature", "features", "feat"),
    "changed": ("изменено", "изменения", "изменён", "улучшено", "улучшения", "changed", "changes", "improved",
                "improvements", "updated"),
    "fixed": ("исправлено", "исправления", "исправление", "исправлены", "фиксы", "фикс", "баги", "fixed", "fixes", "fix",
              "bugfix", "bugfixes"),
    "removed": ("удалено", "удалены", "удалённое", "убрано", "убраны", "убрали", "removed", "remove", "removals", "deleted"),
}
_SECTION_OF = {name: kind for kind, names in _SECTION_NAMES.items() for name in names}
_HTML_TAG = re.compile(r"<tg-emoji\b[^>]*>.*?</tg-emoji>|<[^>]+>", re.I | re.S)
_BR = re.compile(r"<br\s*/?>", re.I)
# маркер списка: значок или «-», «–», «—», «*», «+», «1.» с пробелом после
_BULLET = re.compile(r"^\s*(?:[•·▪▫●○◦‣⁃]\s*|(?:[-–—*+]|\d{1,2}[.)])\s+)")
_VERSION_TITLE = re.compile(r"^(?:sonar\s+)?v?\d+\.\d+(?:\.\d+)?\S*(?:\s*\(\d+\))?$", re.I)
BLOCK_TITLE_MAX = 60   # первая строка блока короче — заголовок: «Заголовок: описание»


def _plain(text: str) -> str:
    """HTML Telegram → текст: custom emoji (вместе с запасным эмодзи) и теги срезаются, `<br>` — перевод строки."""
    return html.unescape(_HTML_TAG.sub("", _BR.sub("\n", text or "")))


def _section_header(line: str) -> tuple[str, str] | None:
    """«✨ Добавлено:», «**Fixed**», «Исправлено: крэш» → (раздел, текст после двоеточия). Строка списка — не заголовок."""
    if _BULLET.match(line):
        return None
    head, _, rest = re.sub(r"^[^\w]+", "", re.sub(r"[*_~`]", "", line)).partition(":")
    kind = _SECTION_OF.get(head.strip().rstrip(".").lower())
    if kind is None:
        return None
    return kind, rest.strip()


def _item(line: str) -> str:
    text = _BULLET.sub("", line, count=1).strip()
    return text if re.search(r"\w", text) else ""


def _block_line(lines: list[str]) -> list[str]:
    """Блок поста до первого раздела → пункты. Список — по пункту на строку; иначе блок — одна строка:
    короткая первая строка — заголовок («Заголовок: описание»), длинная — весь блок как есть."""
    if all(_BULLET.match(ln) for ln in lines):
        return [i for i in map(_item, lines) if i]
    first, rest = _item(lines[0]), " ".join(i for i in map(_item, lines[1:]) if i)
    if not first:
        return [rest] if rest else []
    if not rest:
        return [first]
    if len(first) <= BLOCK_TITLE_MAX and not first.endswith((".", "!", "?", "…")):
        return [f"{first.rstrip(':').strip()}: {rest}"]
    return [f"{first} {rest}"]


def _parse_notes(text: str) -> tuple[dict[str, list[str]], bool]:
    out: dict[str, list[str]] = {"added": [], "changed": [], "fixed": [], "removed": []}
    blocks: list[list[str]] = [[]]
    kind: str | None = None
    for raw in _plain(text).splitlines():
        line = raw.strip()
        if not line:
            if kind is None and blocks[-1]:
                blocks.append([])
            continue
        if hit := _section_header(line):
            kind = hit[0]
            if hit[1] and (item := _item(hit[1])):
                out[kind].append(item)
        elif kind is None:
            blocks[-1].append(line)
        elif item := _item(line):
            out[kind].append(item)
    blocks = [b for b in blocks if b]
    if blocks and _VERSION_TITLE.match(blocks[0][0]):
        # «Sonar 0.5.0» — название поста, не изменение (и когда после него нет пустой строки)
        blocks = [blocks[0][1:]] + blocks[1:] if len(blocks[0]) > 1 else blocks[1:]
    out["changed"] = [i for b in blocks for i in _block_line(b)] + out["changed"]
    return {k: v for k, v in out.items() if v}, kind is not None


def split_notes(text: str) -> dict[str, list[str]]:
    """Пост об обновлении → `{"added": [...], "changed": [...], "fixed": [...], "removed": [...]}`. Разделы — по заголовкам
    «Добавлено:» / «Изменено:» / «Исправлено:» / «Удалено:» (и англ. Added / Changed / Fixed / Removed, без учёта регистра, двоеточие и значок перед ним не нужны);
    пункты — строки списка без маркера. Тематические блоки до первого раздела — в «Изменено», по строке на блок.
    Пустые разделы не возвращаются."""
    return _parse_notes(text)[0]


def note_sections(text: str, platform: str | None = None) -> dict[str, list[str]]:
    """То же для ответов обновлений: есть в тексте заголовок раздела — разделы по заголовкам. Нет заголовков: без `platform` —
    `{}` (клиент разберёт плоский текст сам, по типу коммита `feat:` / `fix:`); с `platform` (`windows` / `ios` / `android`) —
    разделы из строк коммитов CI «- feat(scope): …» (`commit_sections`), без чужих платформ и служебных; нет таких — `{}`."""
    parsed, titled = _parse_notes(text)
    if titled or not platform:
        return parsed if titled else {}
    return commit_sections(text, platform)


def plan(release: dict) -> Plan:
    """Разбор релиза GitHub. Ассет берём по его API-адресу: так работает и с приватным репо (с токеном)."""
    tag = release.get("tag_name", "")
    platform = platform_of(tag)
    assets = {a.get("name"): a for a in release.get("assets") or [] if isinstance(a, dict)}
    if platform == "macos":
        # Один universal-пакет для Apple Silicon и Intel. Образ для ручной установки сюда не попадает.
        name = FILES[platform]
        package, sig = assets.get(name), assets.get(f"{name}.sig")
        if not package or not sig:
            raise BuildError("no_assets")
        version = tag.removeprefix("macos-v")
        _, number = windows_display_parts(version)
        if number is None or not 1 <= number <= 999_999_999:
            raise BuildError("no_version")
        return Plan(platform, version, number, package["url"], int(package.get("size") or 0), sig["url"])
    if platform == "windows":
        sig = next((a for name, a in assets.items() if name and name.endswith("-setup.exe.sig")), None)
        exe = assets.get(sig["name"].removesuffix(".sig")) if sig else None
        if not sig or not exe:
            raise BuildError("no_assets")  # без подписи tauri-plugin-updater обновление не поставит
        number = re.search(r"\(сборка (\d{1,9})\)$", release.get("name") or "")
        build = int(number[1]) if number and release.get("published_at") else None
        return Plan("windows", tag.removeprefix("windows-v"), build, exe["url"], int(exe.get("size") or 0), sig["url"])
    package = assets.get(FILES[platform])      # iPhone — ipa, Android — apk; номер сборки — из тега
    title = IOS_TITLE.match(release.get("name") or "")
    if not package:
        raise BuildError("no_assets")
    if not title:
        raise BuildError("no_version")
    return Plan(platform, title.group(1), int(tag.rsplit("-", 1)[1]), package["url"], int(package.get("size") or 0), None)


def inbox_eligible(release: dict, tag: str) -> bool:
    if (not isinstance(tag, str) or not TAG_RE.fullmatch(tag) or release.get("draft")
            or release.get("tag_name") != tag or len(("bld:self:" + tag).encode()) > 64):
        return False
    try:
        # A release still uploading an unrelated archive (for example dSYM) is fine.
        available = {**release, "assets": [a for a in release.get("assets", []) if isinstance(a, dict)
                                           and a.get("state", "uploaded") == "uploaded"]}
        p = plan(available)
        return bool(p.size > 0 and allowed(p.url) and (not p.sig_url or allowed(p.sig_url)))
    except (BuildError, ValueError, TypeError, KeyError):
        return False


def check_inbox_artifact(con, b: Build, *, required: bool = False) -> None:
    """An old CI copy can be admitted only under the same trust policy as a fresh import."""
    try:
        keys = update_keys.artifact_keys()
        if not keys:
            if required:
                raise BuildError("invalid_artifact_signature")
            return
        row = con.execute("SELECT envelope FROM update_artifacts WHERE tag = ?", (b.tag,)).fetchone()
        if row is not None:
            meta = update_signing.verify_artifact(row["envelope"], keys)
            if (meta["id"], meta["platform"], meta["size"], meta["sha256"]) == (b.tag, b.platform, b.size, b.sha256):
                return
    except update_signing.SigningError:
        pass
    raise BuildError("invalid_artifact_signature")


def _windows_inbox_order(release: dict) -> tuple:
    tag = release["tag_name"]
    version, build = windows_display_parts(tag.removeprefix("windows-v"))
    if build is None:
        match = re.search(r"\(сборка (\d{1,9})\)$", release.get("name") or "")
        build = int(match[1]) if match else 0
    product = tuple(map(int, re.match(r"\d+\.\d+\.\d+", version)[0].split(".")))
    return (build, product, release.get("published_at") or "", tag)


class GitHub:
    """Релизы репо Sonar. Токен необязателен (репо публичное), нужен для приватного репо и лимита 5000/ч."""

    def __init__(self, token: str | None = None):
        self.token = (token or "").strip() or None
        self._windows_inbox: tuple[float, list[dict]] = (0, [])
        self._windows_inbox_lock = asyncio.Lock()

    def _headers(self, url: str, accept: str = "application/vnd.github+json") -> dict[str, str]:
        headers = {"Accept": accept, "User-Agent": "sonar-server", "X-GitHub-Api-Version": "2022-11-28"}
        if self.token and urlsplit(url).hostname in TOKEN_HOSTS:
            headers["Authorization"] = f"Bearer {self.token}"
        return headers

    def _session(self) -> aiohttp.ClientSession:
        return aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S))

    async def _json(self, url: str):
        try:
            async with self._session() as s, s.get(url, headers=self._headers(url)) as r:
                if r.status == 404:
                    raise BuildError("no_release")
                if r.status != 200:
                    raise BuildError("github")
                return await r.json()
        except (aiohttp.ClientError, TimeoutError, ValueError) as err:
            raise BuildError("github") from err

    async def json_file(self, url: str, limit: int = FEED_MAX_BYTES):
        """Маленький JSON с GitHub (latest.json Windows). Редиректы — вручную: каждый адрес проходит
        проверку хоста, токен уходит только самому GitHub. Не вышло — BuildError."""
        try:
            async with self._session() as s:
                for _ in range(MAX_REDIRECTS + 1):
                    if not allowed(url):
                        raise BuildError("bad_host")
                    async with s.get(url, headers=self._headers(url, "application/json"), allow_redirects=False) as r:
                        if r.status in (301, 302, 303, 307, 308):
                            url = urljoin(url, r.headers.get("Location", ""))
                            continue
                        if r.status != 200:
                            raise BuildError("github")
                        raw = await r.content.read(limit + 1)
                        if len(raw) > limit:
                            raise BuildError("too_big")
                        return json.loads(raw)
                raise BuildError("github")
        except (aiohttp.ClientError, TimeoutError, ValueError) as err:
            raise BuildError("github") from err

    async def releases(self) -> list[dict]:
        data = await self._json(f"{API}/releases?per_page=30")
        return [r for r in data if isinstance(r, dict) and not r.get("draft") and TAG_RE.match(r.get("tag_name", ""))]

    async def inbox_on_main(self, tag: str) -> bool:
        platform_of(tag)
        data = await self._json(f"{API}/compare/main...{quote(tag, safe='')}")
        return isinstance(data, dict) and data.get("status") in ("identical", "behind")

    async def verified_candidate(self, rel: dict) -> Candidate:
        """Check the official CI provenance and bind the preview to immutable identities.

        The signed artifact format authenticates tag + bytes, not source SHA.
        Source provenance still relies on the authorised GitHub candidate workflow
        and its exact tag/release identity; older/ambiguous metadata is rejected.
        """
        tag = rel.get("tag_name") if isinstance(rel, dict) else None
        if not isinstance(tag, str) or not rel.get("prerelease") or not inbox_eligible(rel, tag):
            raise BuildError("bad_target")
        p = plan(rel)
        source, published = rel.get("target_commitish"), rel.get("published_at")
        if (not isinstance(source, str) or not re.fullmatch(r"[a-f0-9]{40}", source)
                or not isinstance(published, str) or type(rel.get("id")) is not int):
            raise BuildError("bad_target")
        ref = await self._json(f"{API}/git/ref/tags/{quote(tag, safe='')}")
        obj = ref.get("object") if isinstance(ref, dict) else None
        if not isinstance(obj, dict):
            raise BuildError("bad_target")
        if obj.get("type") == "tag":
            ref = await self._json(f"{API}/git/tags/{quote(str(obj.get('sha')), safe='')}")
            obj = ref.get("object") if isinstance(ref, dict) else None
        if not isinstance(obj, dict) or obj.get("type") != "commit" or obj.get("sha") != source:
            raise BuildError("bad_target")
        uploaded = [a for a in rel["assets"] if isinstance(a, dict) and a.get("state") == "uploaded"]
        assets = {a.get("name"): a for a in uploaded}
        if len(assets) != len(uploaded):
            raise BuildError("bad_target")
        package, signed = assets.get(FILES[p.platform]), assets.get(ARTIFACT_SIGNATURE)
        if (not package or not signed or package.get("size") != p.size
                or not re.fullmatch(r"sha256:[a-f0-9]{64}", str(package.get("digest")))
                or type(package.get("id")) is not int or type(signed.get("id")) is not int
                or type(signed.get("size")) is not int
                or not 0 < signed["size"] <= update_signing.MAX_JWS_LENGTH + 1):
            raise BuildError("invalid_artifact_signature")
        pair = None
        if p.platform in DESKTOP:
            original = next((a for a in uploaded if a.get("url") == p.url), None)
            pair = next((a for a in uploaded if a.get("url") == p.sig_url), None)
            if (not original or original.get("digest") != package["digest"]
                    or original.get("size") != p.size or not pair
                    or type(pair.get("id")) is not int or type(pair.get("size")) is not int
                    or not 0 < pair["size"] <= SIG_MAX_BYTES):
                raise BuildError("invalid_artifact_signature")
        keys = update_keys.artifact_keys()
        if not keys:
            raise BuildError("invalid_artifact_signature")
        with TemporaryDirectory(prefix="sonar-candidate-proof-") as directory:
            path = Path(directory) / "artifact.jws"
            size, digest = await self.download(signed["url"], path, limit=update_signing.MAX_JWS_LENGTH + 1)
            if (size, "sha256:" + digest) != (signed["size"], signed.get("digest")):
                raise BuildError("invalid_artifact_signature")
            try:
                envelope = path.read_text("ascii").strip()
                meta = update_signing.verify_artifact(envelope, keys)
            except (UnicodeError, update_signing.SigningError):
                raise BuildError("invalid_artifact_signature") from None
            if (meta["platform"], meta["id"], meta["size"], "sha256:" + meta["sha256"]) != (
                    p.platform, tag, p.size, package["digest"]):
                raise BuildError("invalid_artifact_signature")
            signature = None
            if pair is not None:
                size, digest = await self.download(pair["url"], path, limit=SIG_MAX_BYTES)
                signature = path.read_text("utf-8").strip()
                if ((size, "sha256:" + digest) != (pair["size"], pair.get("digest"))
                        or not signature):
                    raise BuildError("invalid_artifact_signature")
        b = Build(id=0, platform=p.platform, channel="release", tag=tag, version=p.version, build=p.build,
                  notes=clean_notes(ci_notes(rel)), signature=signature, file=FILES[p.platform], size=p.size,
                  sha256=meta["sha256"], published_at=meta["published_at"], published_by="ci", revoked=False)
        event_filter = "" if b.platform == "macos" else "&event=workflow_dispatch"
        page = await self._json(f"{API}/actions/workflows/{b.platform}.yml/runs"
                                f"?head_sha={source}&status=success&per_page=100{event_filter}")
        runs = page.get("workflow_runs") if isinstance(page, dict) else None
        if not isinstance(runs, list) or type(page.get("total_count")) is not int or page["total_count"] != len(runs):
            raise BuildError("bad_target")
        matches = []
        for run in runs:
            if not (isinstance(run, dict) and run.get("head_branch") == "main"
                    and run.get("head_sha") == source and run.get("path") == f".github/workflows/{b.platform}.yml"
                    and run.get("status") == "completed" and run.get("conclusion") == "success"
                    and isinstance(run.get("repository"), dict) and run["repository"].get("full_name") == REPO
                    and isinstance(run.get("head_repository"), dict) and run["head_repository"].get("full_name") == REPO
                    and isinstance(run.get("created_at"), str) and isinstance(run.get("updated_at"), str)
                    and run["created_at"] <= published <= run["updated_at"]
                    and (b.platform not in DESKTOP or run.get("run_number") == b.display_build)
                    and type(run.get("id")) is int and run["id"] > 0
                    and type(run.get("run_attempt")) is int and run["run_attempt"] > 0):
                continue
            if b.platform == "macos":
                # macos.yml has no run-name and admits both actual owner-only paths.
                # A successful universal build alone is not a published candidate.
                owner = run["repository"].get("owner")
                if not (run.get("event") in ("push", "workflow_dispatch") and isinstance(owner, dict)
                        and owner.get("login") == REPO.split("/")[0]
                        and type(owner.get("id")) is int and owner["id"] > 0
                        and all(isinstance(run.get(key), dict) and run[key].get("login") == owner["login"]
                                and run[key].get("id") == owner["id"] for key in ("actor", "triggering_actor"))):
                    continue
                jobs_page = await self._json(f"{API}/actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs?per_page=100")
                jobs = jobs_page.get("jobs") if isinstance(jobs_page, dict) else None
                if not isinstance(jobs, list) or jobs_page.get("total_count") != len(jobs):
                    continue
                by_name = {job.get("name"): job for job in jobs if isinstance(job, dict)}
                if len(by_name) != len(jobs) or set(by_name) != {"push-request", "universal", "candidate"}:
                    continue
                gate = "success" if run["event"] == "push" else "skipped"
                if any(by_name[name].get("status") != "completed" or by_name[name].get("conclusion") != expected
                       or by_name[name].get("head_sha") != source or by_name[name].get("run_id") != run["id"]
                       or by_name[name].get("run_attempt") != run["run_attempt"]
                       for name, expected in (("push-request", gate), ("universal", "success"), ("candidate", "success"))):
                    continue
                candidate = by_name["candidate"]
                if not (isinstance(candidate.get("started_at"), str) and isinstance(candidate.get("completed_at"), str)
                        and candidate["started_at"] <= published <= candidate["completed_at"]):
                    continue
            elif (run.get("event") != "workflow_dispatch" or run.get("display_title") not in
                    (f"Sonar candidate {source}", f"Sonar candidate {source} (access)")):
                continue
            matches.append(run)
        if len(matches) != 1:
            raise BuildError("bad_target")
        run = matches[0]
        identity = (b.tag, source, rel["id"], published, package["id"], signed["id"],
                    pair["id"] if pair else None, run["id"], run["run_attempt"])
        return Candidate(b, identity, p, envelope, rel)

    async def main_sha(self) -> str:
        tip = await self._json(f"{API}/commits/main")
        sha = tip.get("sha") if isinstance(tip, dict) else None
        if not isinstance(sha, str) or not re.fullmatch(r"[a-f0-9]{40}", sha):
            raise BuildError("github")
        return sha

    async def check_candidate_sources(self, sha: str, identities: tuple) -> None:
        """Allow a server update to reuse candidates with identical client inputs."""
        markers = {".github/release-requests/all.txt", ".github/release-requests/macos.txt",
                   ".github/release-requests/windows.txt"}

        def unaffected(path):
            return isinstance(path, str) and (path in markers or path.startswith("server/")
                                              or path == "docs/RELEASE_CANDIDATES.md")

        for source in dict.fromkeys(identity[1] for identity in identities):
            data = await self._json(f"{API}/compare/{source}...{sha}")
            if not isinstance(data, dict):
                raise BuildError("github")
            base_commit, merge_commit = data.get("base_commit"), data.get("merge_base_commit")
            if not isinstance(base_commit, dict) or not isinstance(merge_commit, dict):
                raise BuildError("github")
            base, merge = base_commit.get("sha"), merge_commit.get("sha")
            count = data.get("total_commits")
            commits, files = data.get("commits"), data.get("files")
            if data.get("status") == "identical" and base == source == sha and merge == sha:
                continue
            if (data.get("status") != "ahead" or base != source or base != merge
                    or type(count) is not int or not 1 <= count <= 100
                    or not isinstance(commits, list) or len(commits) != count
                    or not isinstance(commits[-1], dict) or commits[-1].get("sha") != sha
                    or not isinstance(files, list) or len(files) >= 300
                    or any(not isinstance(f, dict) or not unaffected(f.get("filename"))
                           or (f.get("previous_filename") and not unaffected(f["previous_filename"]))
                           for f in files)):
                raise BuildError("bad_target")
        if await self.main_sha() != sha:
            raise BuildError("bad_target")

    async def inbox_page(self, page: int) -> tuple[list[dict], bool]:
        """One bounded page of official release candidates, no download or publication."""
        limit = 16
        data = await self._inbox_releases(page, limit=limit)
        # Count before filtering: a page of site releases must not hide older app builds.
        return [r for r in data if isinstance(r, dict)], len(data) == limit

    async def windows_inbox_page(self, page: int, *, refresh: bool = False) -> tuple[list[dict], bool]:
        """Сначала собрать каталог Windows целиком, затем отсортировать и разложить по страницам."""
        async with self._windows_inbox_lock:
            expires, rows = self._windows_inbox
            if refresh or expires <= monotonic():
                rows_by_tag = {}
                index = 1
                while True:
                    data = await self._inbox_releases(index, limit=100)
                    for release in data:
                        if not isinstance(release, dict):
                            continue
                        tag = release.get("tag_name")
                        if isinstance(tag, str) and tag.startswith("windows-v") and TAG_RE.fullmatch(tag) and not release.get("draft"):
                            rows_by_tag[tag] = release
                    if len(data) < 100:
                        break
                    index += 1
                rows = sorted(rows_by_tag.values(), key=_windows_inbox_order, reverse=True)
                self._windows_inbox = (monotonic() + 60, rows)
        start = (page - 1) * 8
        return rows[start:start + 8], len(rows) > start + 8

    async def _inbox_releases(self, page: int, *, limit: int) -> list:
        data = await self._json(f"{API}/releases?per_page={limit}&page={page}")
        if not isinstance(data, list):
            raise BuildError("github")
        return data

    async def inbox_actions_page(self, platform: str, page: int):
        """Отдельная read-only инвентаризация архивов; это никогда не источник builds.publish."""
        from . import actions_inbox
        return await actions_inbox.page(self._json, platform, page)

    async def release(self, tag: str) -> dict:
        platform_of(tag)
        return await self._json(f"{API}/releases/tags/{quote(tag, safe='')}")   # `+` в теге — %2B

    async def download(self, url: str, dest: Path, limit: int = MAX_BYTES) -> tuple[int, str]:
        """Качает в `dest` через временный файл рядом; возвращает (размер, sha256). Редиректы — вручную,
        чтобы каждый адрес прошёл проверку хоста и токен не ушёл на CDN."""
        part = dest.with_name(f".{dest.name}.{secrets.token_hex(4)}.part")
        try:
            async with self._session() as s:
                for _ in range(MAX_REDIRECTS + 1):
                    if not allowed(url):
                        raise BuildError("bad_host")
                    headers = self._headers(url, "application/octet-stream")
                    async with s.get(url, headers=headers, allow_redirects=False) as r:
                        if r.status in (301, 302, 303, 307, 308):
                            url = urljoin(url, r.headers.get("Location", ""))
                            continue
                        if r.status != 200:
                            raise BuildError("github")
                        size, digest = 0, hashlib.sha256()
                        with part.open("wb") as f:
                            async for chunk in r.content.iter_chunked(64 * 1024):
                                size += len(chunk)
                                if size > limit:
                                    raise BuildError("too_big")
                                digest.update(chunk)
                                f.write(chunk)
                    os.replace(part, dest)
                    return size, digest.hexdigest()
                raise BuildError("github")
        except (aiohttp.ClientError, TimeoutError) as err:
            raise BuildError("github") from err
        finally:
            part.unlink(missing_ok=True)


# ---- база и диск ----

def root(data_dir: Path) -> Path:
    return data_dir / "builds"


def build_dir(data_dir: Path, channel: str, platform: str, tag: str) -> Path:
    base = root(data_dir).resolve()
    if channel not in CHANNELS or platform not in FILES or platform_of(tag) != platform:
        raise BuildError("bad_tag")
    d = (base / channel / platform / tag).resolve()
    if base not in d.parents:
        raise BuildError("bad_tag")
    return d


def file_path(data_dir: Path, b: Build) -> Path:
    return build_dir(data_dir, b.channel, b.platform, b.tag) / FILES[b.platform]


def _audience(raw: str | None) -> tuple[tuple[str, ...] | None, int | None, bool]:
    """`audience_json`: список id (только люди) или `{"ids": [...], "percent": n, "deep": true}` (процент и Deep — по желанию)."""
    try:
        data = json.loads(raw) if raw else None
    except ValueError:
        return None, None, False
    percent, deep = None, False
    raw_data = data
    if isinstance(data, dict):
        deep = data.get("deep") is True
        if "percent" in data:
            p = data["percent"]
            valid = isinstance(p, int) and not isinstance(p, bool) and ROLLOUT_MIN <= p <= ROLLOUT_MAX
            # битый процент — закрыто (0 %: только люди из списка), а не «всем»
            percent = p if valid else 0
        data = data.get("ids")
    ids = tuple(str(x) for x in data) if isinstance(data, list) and data else None
    if isinstance(raw_data, dict) and not ids and percent is None and not deep:
        percent = 0   # словарь без людей, процента и Deep — битые данные: закрыто, а не «всем»
    return ids, percent, deep


def _audience_json(ids: list[str] | tuple[str, ...] | None, percent: int | None, deep: bool = False) -> str | None:
    if percent is not None or deep:
        out: dict = {"ids": list(ids or [])}
        if percent is not None:
            out["percent"] = percent
        if deep:
            out["deep"] = True
        return json.dumps(out)
    return json.dumps(list(ids)) if ids else None


def _row(r: sqlite3.Row | tuple) -> Build:
    (id_, platform, channel, tag, version, build, notes_json, signature, file, size, sha256, published_at,
     published_by, revoked, audience_json, minimum, on_site) = r
    ids, percent, deep = _audience(audience_json)
    return Build(id_, platform, channel, tag, version, build, json.loads(notes_json), signature, file, size, sha256,
                 published_at, published_by, bool(revoked), ids, minimum or None, percent, bool(on_site), deep)


def in_rollout(platform: str, user_id: str, percent: int) -> bool:
    """Корзина пользователя 0…99 — от платформы и id, без соли сборки: следующую сборку процентом первыми получают
    те же люди, а 30 % → 60 % только добавляет новых."""
    bucket = int(hashlib.sha256(f"{platform}:{user_id}".encode()).hexdigest()[:8], 16) % 100
    return bucket < percent


def visible_to(b: Build, user_id: str | None, con: sqlite3.Connection | None = None) -> bool:
    """Видна ли сборка пользователю по аудитории. Без сессии — только сборки для всех. Сборка для Deep видна, если передана
    база (`con`) и у пользователя Deep действует сейчас; без базы — как «часть людей» (на сайте для всех её нет)."""
    if b.audience is None and b.rollout is None and not b.deep:
        return True
    if user_id is None:
        return False
    if b.audience and user_id in b.audience:
        return True
    if b.deep and con is not None and subs.effective(con, user_id):
        return True
    return b.rollout is not None and in_rollout(b.platform, user_id, b.rollout)


COLUMNS = ("id, platform, channel, tag, version, build, notes_json, signature, file, size, sha256, published_at, "
           "published_by, revoked, audience_json, minimum, on_site")


def listing(con: sqlite3.Connection) -> list[Build]:
    """Выпущенные сборки с файлами (админка, бот): убранные чисткой не предлагаем — их можно выпустить заново."""
    rows = con.execute(f"SELECT {COLUMNS} FROM builds WHERE file != '' ORDER BY published_at DESC, id DESC").fetchall()
    return [_row(r) for r in rows]


def get(con: sqlite3.Connection, build_id: int) -> Build | None:
    r = con.execute(f"SELECT {COLUMNS} FROM builds WHERE id = ?", (build_id,)).fetchone()
    return _row(r) if r else None


# Пауза распространения (rollout_guard.py, build_pauses.py): действующая пауза — строка с `resumed_at IS NULL`. Сборка на паузе не
# предлагается клиентам и не отдаётся с сайта, но остаётся в базе и на диске — после «Возобновить» всё возвращается. Пауза и отзыв
# (`revoked`) независимы: у отозванной сборки может быть и пауза, и снятие одного не снимает другого.
PAUSED_SQL = "EXISTS (SELECT 1 FROM build_pauses WHERE build_pauses.build_id = builds.id AND build_pauses.resumed_at IS NULL)"
PAUSED_MESSAGE = "Сборка на паузе: сначала возобнови"


def is_paused(con: sqlite3.Connection, build_id: int) -> bool:
    return con.execute("SELECT 1 FROM build_pauses WHERE build_id = ? AND resumed_at IS NULL", (build_id,)).fetchone() is not None


def _paused_rows(con: sqlite3.Connection, platform: str, channels: tuple[str, ...], live_only: bool = False) -> list[Build]:
    marks = ",".join("?" * len(channels))
    live = " AND revoked = 0 AND file != ''" if live_only else ""
    rows = con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel IN ({marks}) AND {PAUSED_SQL}{live}",
                       (platform, *channels)).fetchall()
    return [_row(r) for r in rows]


def has_paused(con: sqlite3.Connection, platform: str, channel: str) -> bool:
    """Есть ли у платформы сборка на паузе в канале или в младших (их видит канал, как в `current`).
    Отозванная сборка и сборка без файла не считаются: старая пауза не должна навсегда закрыть запасную ссылку."""
    return bool(_paused_rows(con, platform, tuple(c for c in CHANNELS if RANK[c] <= RANK.get(channel, 0)), live_only=True))


def is_version_paused(con: sqlite3.Connection, platform: str, version: str | None) -> bool:
    """Совпадает ли версия (из ленты GitHub) с версией сборки платформы на паузе, в любом канале."""
    version = (version or "").strip().lstrip("v")
    if not version:
        return False
    return any(b.version == version or (platform not in BUILD_NUMBERED and windows_key(b.version) == windows_key(version))
               for b in _paused_rows(con, platform, CHANNELS))


def _latest(con: sqlite3.Connection, platform: str, channel: str, user_id: str | None = None) -> Build | None:
    # Аудиторию проверяем в Python. Важна исходная дата, независимо от канала.
    rows = con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel = ? AND revoked = 0 "
                       f"AND file != '' AND NOT {PAUSED_SQL} ORDER BY published_at DESC, id DESC", (platform, channel)).fetchall()
    seen = [b for b in map(_row, rows) if visible_to(b, user_id, con)]
    return max(seen, key=_release_key) if seen else None


_WIN_VERSION = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)(?:\+(\d+))?")


def windows_key(version: str | None) -> tuple[int, ...]:
    """Версия Windows → (X, Y, Z, N): `1.2.3+45` — N это номер сборки CI, без `+N` — 0 (старые теги `0.4.354`)."""
    version = (version or "").strip()
    if m := _WIN_VERSION.match(version):
        x, y, z, n = m.groups()
        return int(x), int(y), int(z), int(n or 0)
    nums = [int(n) for n in re.findall(r"\d+", version)[:3]]
    return tuple(nums + [0] * (4 - len(nums)))


def _pin_key(platform: str, channel: str) -> str:
    return f"build_pin:{platform}:{channel}"


def selected_id(con: sqlite3.Connection, platform: str, channel: str) -> int | None:
    raw = kv_get(con, _pin_key(platform, channel))
    return int(raw) if raw else None


def _clear_pin(con: sqlite3.Connection, b: Build) -> None:
    con.execute("DELETE FROM kv WHERE key = ? AND value = ?", (_pin_key(b.platform, b.channel), str(b.id)))


def select_build(con: sqlite3.Connection, build_id: int, enable: bool) -> Build:
    with tx(con):
        b = get(con, build_id)
        if b is None or b.revoked or b.removed:
            raise BuildError("no_build")
        if enable:
            kv_set(con, _pin_key(b.platform, b.channel), str(b.id))
        else:
            _clear_pin(con, b)
    return b


def _release_key(b: Build) -> tuple[int, int]:
    return b.published_at, b.id


def current(con: sqlite3.Connection, platform: str, channel: str, user_id: str | None = None) -> Build | None:
    """Текущая сборка канала для пользователя (`user_id` — из сессии запроса; без неё — только сборки для всех).
    Канал видит и все младшие: dev — dev, beta и release; beta — beta и release; release — только release. Берём ту,
    у которой дата выпуска позже (при равной — из старшего канала), — хотфикс релиза не перебивает более новую бету.
    Права на канал здесь не проверяются: запрошенный канал заранее понижает `api/updates.py`. Сборка на паузе не предлагается, а
    закрепление на ней не действует (запись не стирается): берётся следующая, как будто закрепления нет."""
    chosen = selected_id(con, platform, channel)
    if chosen:
        b = get(con, chosen)
        if (b and b.channel == channel and b.platform == platform and not b.revoked
                and not b.removed and not is_paused(con, b.id) and visible_to(b, user_id, con)):
            return b
    visible = [c for c in CHANNELS if RANK[c] <= RANK.get(channel, 0)]
    found = [(c, b) for c in visible if (b := _latest(con, platform, c, user_id)) is not None]
    return max(found, key=lambda cb: (cb[1].published_at, RANK[cb[0]], cb[1].id))[1] if found else None


HISTORY_MAX = 50


def history(con: sqlite3.Connection, platform: str, channel: str, user_id: str | None = None,
            since: tuple[int, ...] | None = None) -> list[Build]:
    """История для «Что нового»: сборки платформы новее `since` (версия или номер для поиска даты) и не новее текущей для канала
    и пользователя, без отозванных и закрытых от него. Бета видит и релизы; одна версия в обоих каналах — одной записью
    (релизной); dev — тоже релизы и бета, сборки CI без описаний в историю не идут. Новые сверху, не больше `HISTORY_MAX`. Берёт и сборки без файла (их убрала `prune`): заметки остаются."""
    top = current(con, platform, channel, user_id)
    if top is None:
        return []
    channels = ("release", "beta") if channel in ("beta", "dev") else ("release",)  # dev видит и бету (как `current`)
    marks = ",".join("?" * len(channels))
    rows = con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel IN ({marks}) AND revoked = 0 "
                       f"AND NOT {PAUSED_SQL} ORDER BY published_at DESC, id DESC", (platform, *channels)).fetchall()
    available = [b for b in map(_row, rows) if visible_to(b, user_id, con)]
    # одинаковая дата выпуска у нескольких сборок (дата релиза GitHub с точностью до секунды) — порядок по id, как в `_release_key`
    start = max((_release_key(b) for b in available if since is not None and
                 ((b.build,) if platform in BUILD_NUMBERED else windows_key(b.version)) == since), default=(0, 0))
    by_tag: dict[str, Build] = {}
    for b in available:
        if start < _release_key(b) and b.published_at <= top.published_at and (b.tag not in by_tag or b.channel == "release"):
            by_tag[b.tag] = b
    return sorted(by_tag.values(), key=_release_key, reverse=True)[:HISTORY_MAX]


def pinned(con: sqlite3.Connection, platform: str, channel: str, tag: str, any_state: bool = False) -> Build | None:
    """Сборка канала по тегу. Без `any_state` — только отдаваемая: не отозванная, с файлом и не на паузе."""
    revoked = "" if any_state else f" AND revoked = 0 AND file != '' AND NOT {PAUSED_SQL}"
    r = con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel = ? AND tag = ?{revoked}",
                    (platform, channel, tag)).fetchone()
    return _row(r) if r else None


def site_builds(con: sqlite3.Connection, platform: str) -> list[tuple[Build, bool]]:
    """Версии для «Скачать» на сайте (решение владельца 2026-12-06): релизные, не отозванные, для всех (без аудитории и
    процента) — те, что владелец отметил «Показывать на сайте», и всегда текущая релизная. Новые сверху; `True` — текущая."""
    cur = current(con, platform, "release")      # без пользователя — только сборки для всех
    rows = con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel = 'release' AND revoked = 0 "
                       f"AND file != '' AND NOT {PAUSED_SQL}", (platform,)).fetchall()
    shown = [b for b in map(_row, rows) if visible_to(b, None) and (b.on_site or (cur is not None and b.id == cur.id))]
    shown.sort(key=_release_key, reverse=True)
    return [(b, cur is not None and b.id == cur.id) for b in shown]


def set_on_site(con: sqlite3.Connection, build_id: int, on_site: bool) -> Build:
    """«Показывать на сайте» / «Скрыть с сайта». Только у релизных сборок: бета на сайт не попадает никогда."""
    b = get(con, build_id)
    if b is None:
        raise BuildError("no_build")
    if b.channel != "release":
        raise BuildError("not_release")
    with tx(con):
        con.execute("UPDATE builds SET on_site = ? WHERE id = ?", (int(on_site), build_id))
    b = get(con, build_id)
    assert b is not None
    return b


def prune(con: sqlite3.Connection, data_dir: Path, platform: str, channel: str, keep: int = KEEP,
          *, published_tag: str | None = None) -> list[str]:
    """Оставить файлы `keep` последних сборок канала — и всегда последней сборки для всех: после нескольких выпусков
    процентом остальные люди (и «Скачать» на сайте) не должны остаться без сборки. Сборки «на сайте» не трогает.
    У остальных удаляются только файлы с диска; строка остаётся с `file = ''` и `size = 0` (решение владельца 2026-12-06:
    «Что нового» помнит старые версии, `history`), но ни обновления, ни сайт, ни админка её не предлагают."""
    rows = list(map(_row, con.execute(f"SELECT {COLUMNS} FROM builds WHERE platform = ? AND channel = ? "
                                      "AND file != '' ORDER BY published_at DESC, id DESC", (platform, channel))))
    paused = {b.id for b in rows if is_paused(con, b.id)}   # файлы сборки на паузе нужны для «Возобновить»; предложить её нельзя
    public = max((b for b in rows if not b.revoked and b.id not in paused and visible_to(b, None)), key=_release_key, default=None)
    # У восстановленной сборки остаётся исходная дата. До следующего выпуска даём закрепить её на сайте.
    # отмеченные «Показывать на сайте» владелец оставил для выбора версии — их не чистим (2026-12-06),
    # но только пока они реально видны на сайте: отозванная или закрытая сборка с флагом чистится как обычная
    chosen = selected_id(con, platform, channel)
    protected_ids = {chosen}
    if channel == "beta":
        # A newer private test must not evict the last reviewed package from the subscriber feed.
        from . import subscriber_beta
        reviewed = subscriber_beta.newest(con, platform)
        if reviewed is not None:
            protected_ids.add(reviewed.id)
    old = [(b.id, b.tag) for b in rows[keep:]
           if b.id not in protected_ids and b.id not in paused and b.tag != published_tag and b is not public and not (b.on_site and not b.revoked and visible_to(b, None))]
    with tx(con):
        con.executemany("UPDATE builds SET file = '', size = 0 WHERE id = ?", [(id_,) for id_, _ in old])
    for _, tag in old:
        shutil.rmtree(build_dir(data_dir, channel, platform, tag), ignore_errors=True)
    return [tag for _, tag in old]


def public_macos_installer(con: sqlite3.Connection, data_dir: Path) -> Build | None:
    """Only a current unrestricted macOS release with a verified cached DMG."""
    from . import macos_installer
    installer = macos_installer.cached(con, data_dir)
    return installer.build if installer is not None else None


async def publish(con: sqlite3.Connection, data_dir: Path, gh: GitHub, tag: str, channel: str,
                  notes: dict[str, str], admin: str, audience: list[str] | None = None,
                  minimum: str | None = None, rollout: int | None = None, deep: bool = False, *,
                  inbox_current: Callable[[], bool] | None = None) -> Build:
    """Скачать сборку `tag` с GitHub и выпустить в канал. Повторный выпуск того же тега обновляет описание,
    перекачивает файлы и снимает отзыв; дата выпуска не меняется — старая сборка не становится «текущей»."""
    chan = channel_of(channel)
    if chan is None:
        raise BuildError("bad_channel")
    minimum = clean_minimum(platform_of(tag), minimum)
    clean = clean_notes(notes)
    release = await gh.release(tag)
    if inbox_current is not None and (chan != "dev" or not inbox_eligible(release, tag)):
        raise BuildError("no_release")
    p = plan(release)
    if p.platform != platform_of(tag) or release.get("tag_name") != tag:
        raise BuildError("bad_tag")
    if con.execute(f"SELECT 1 FROM builds WHERE platform = ? AND tag = ? AND channel != ? AND {PAUSED_SQL}",
                   (p.platform, tag, chan)).fetchone() is not None:
        raise BuildError("paused")   # тег, который остановил сторож в одном канале, нельзя выпустить в другой в обход паузы
    artifact_url = next((asset.get("url") for asset in release.get("assets", ())
                         if isinstance(asset, dict) and asset.get("name") == ARTIFACT_SIGNATURE), None)
    published = None
    if release.get("published_at"):
        try:
            date = datetime.fromisoformat(release["published_at"])
            if date.tzinfo is None:
                raise ValueError
            published = int(date.timestamp() * 1000)
        except (ValueError, TypeError, OverflowError, OSError) as exc:
            raise BuildError("github") from exc
    d = build_dir(data_dir, chan, p.platform, tag)
    was = pinned(con, p.platform, chan, tag, any_state=True)
    if published is None:
        published = con.execute("SELECT MIN(published_at) FROM builds WHERE platform = ? AND tag = ?",
                                (p.platform, tag)).fetchone()[0]
    d.parent.mkdir(parents=True, exist_ok=True)
    name = FILES[p.platform]
    with TemporaryDirectory(prefix=".import-", dir=d.parent) as temp:
        stage = Path(temp)
        size, sha256 = await gh.download(p.url, stage / name)
        if p.size and size != p.size:
            raise BuildError("github")
        signature = None
        if p.sig_url:
            await gh.download(p.sig_url, stage / f"{name}.sig", limit=SIG_MAX_BYTES)
            signature = (stage / f"{name}.sig").read_text("utf-8").strip() or None
            if not signature:
                raise BuildError("no_assets")
        envelope, signed = None, None
        if artifact_url is not None:
            await gh.download(artifact_url, stage / ARTIFACT_SIGNATURE, limit=update_signing.MAX_JWS_LENGTH + 1)
            try:
                envelope = (stage / ARTIFACT_SIGNATURE).read_text("ascii").strip()
                keys = update_keys.artifact_keys()
                if keys:
                    signed = update_signing.verify_artifact(envelope, keys)
                    if (signed["id"], signed["platform"], signed["sha256"], signed["size"]) != (tag, p.platform, sha256, size):
                        raise update_signing.SigningError("Не совпадают метаданные файла")
            except update_signing.UntrustedKeyError:
                # Ключ CI сменили, а доверенные ключи сервера ещё старые: выпуск не блокируем, но и подписанную
                # запись не храним — строгие клиенты её не получат, переходные получат обычную ленту.
                log.warning("Сборка %s подписана недоверенным ключом, подписанная запись не сохранена", tag)
                signed = None
            except (UnicodeError, update_signing.SigningError):
                raise BuildError("invalid_artifact_signature") from None
            (stage / ARTIFACT_SIGNATURE).unlink()
        if (inbox_current is not None or p.platform == "macos") and update_keys.artifact_keys() and signed is None:
            raise BuildError("invalid_artifact_signature")
        rel = f"{chan}/{p.platform}/{tag}/{name}"
        with tx(con):
            if inbox_current is not None:
                # Карточка или полномочия могли измениться за время загрузки.
                if not inbox_current():
                    raise BuildError("bad_target")
                live = pinned(con, p.platform, chan, tag, any_state=True)
                if (live != was or (live is not None and (live.revoked or not live.removed))
                        or con.execute(f"SELECT 1 FROM builds WHERE platform=? AND tag=? AND {PAUSED_SQL}",
                                       (p.platform, tag)).fetchone()):
                    raise BuildError("bad_target")  # old menu/download must never undo a newer decision
            previous = con.execute("SELECT sha256, size, published_at FROM update_artifacts WHERE tag = ?", (tag,)).fetchone()
            if previous is not None:
                if (sha256, size) != (previous["sha256"], previous["size"]):
                    raise BuildError("invalid_artifact_signature")
                if signed is not None and signed["published_at"] != previous["published_at"]:
                    raise BuildError("invalid_artifact_signature")
                published = previous["published_at"]
            if signed is not None:
                published = signed["published_at"]
                con.execute(
                    "INSERT INTO update_artifacts (tag, sha256, size, published_at, envelope) VALUES (?, ?, ?, ?, ?) "
                    "ON CONFLICT (tag) DO UPDATE SET envelope = excluded.envelope",
                    (tag, sha256, size, published, envelope),
                )
            d.mkdir(parents=True, exist_ok=True)
            if p.sig_url:
                os.replace(stage / f"{name}.sig", d / f"{name}.sig")
            os.replace(stage / name, d / name)
            con.execute(
                "INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
                "published_at, published_by, audience_json, minimum) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                "ON CONFLICT (platform, channel, tag) DO UPDATE SET version = excluded.version, build = excluded.build, "
                "published_at = excluded.published_at, notes_json = excluded.notes_json, signature = excluded.signature, file = excluded.file, "
                "size = excluded.size, sha256 = excluded.sha256, published_by = excluded.published_by, revoked = 0, "
                "audience_json = excluded.audience_json, minimum = excluded.minimum",
                (p.platform, chan, tag, p.version, p.build, json.dumps(clean, ensure_ascii=False), signature, rel, size,
                 sha256, published or (was.published_at if was else now_ms()), admin, _audience_json(audience, rollout, deep), minimum))
            if p.platform == "macos":
                from . import macos_installer
                macos_installer.record_pin(con, release, tag, sha256, size)
    prune(con, data_dir, p.platform, chan, published_tag=tag)
    b = pinned(con, p.platform, chan, tag, any_state=True)   # повторный выпуск сборки на паузе паузу не снимает
    assert b is not None
    return b


def remove(con: sqlite3.Connection, data_dir: Path, build_id: int) -> Build:
    """Удалить сборку совсем: строку и файлы на диске (бот, «Убрать с сайта» — решение владельца 2026-11-28:
    без «Вернуть», место не занимает)."""
    b = get(con, build_id)
    if b is None:
        raise BuildError("no_build")
    with tx(con):
        _clear_pin(con, b)
        con.execute("DELETE FROM builds WHERE id = ?", (build_id,))
        # builds.id без AUTOINCREMENT: SQLite переиспользует максимальный id, новая сборка унаследовала бы чужую паузу и алерты
        con.execute("DELETE FROM build_pauses WHERE build_id = ?", (build_id,))
        con.execute("DELETE FROM rollout_alerts WHERE build_id = ?", (build_id,))
    shutil.rmtree(build_dir(data_dir, b.channel, b.platform, b.tag), ignore_errors=True)
    return b


def set_revoked(con: sqlite3.Connection, build_id: int, revoked: bool) -> Build:
    """Отозвать (клиенты перестают её видеть, файлы остаются) или вернуть."""
    with tx(con):
        if revoked and (target := get(con, build_id)):
            _clear_pin(con, target)
        cur = con.execute("UPDATE builds SET revoked = ? WHERE id = ?", (int(revoked), build_id))
    if cur.rowcount == 0:
        raise BuildError("no_build")
    b = get(con, build_id)
    assert b is not None
    return b


# ---- аудитория, обязательность, бета → релиз (ADMIN.md §2) ----

WIN_MIN_RE = re.compile(r"^\d{1,4}\.\d{1,4}\.\d{1,6}$")
BUILD_MIN_RE = re.compile(r"^\d{1,9}$")
AUDIENCE_MAX = 50
ROLLOUT_MIN, ROLLOUT_MAX = 1, 99
PERCENT_RE = re.compile(r"^(\d{1,3})%$")


def clean_minimum(platform: str, raw: str | None) -> str | None:
    """«Обязательное»: ПК — версия `0.3.0`, iPhone и Android — номер сборки. Пусто — не обязательное."""
    raw = (raw or "").strip()
    if not raw or raw == "0":
        return None
    if not (BUILD_MIN_RE if platform in BUILD_NUMBERED else WIN_MIN_RE).match(raw):
        raise BuildError("bad_minimum")
    return raw


def resolve_audience(con: sqlite3.Connection, raw: str | None) -> list[str] | None:
    """Аудитория из админки: логины или `@username` через пробел / запятую → id. Пусто — все. Незнакомый — ошибка,
    а не молча «всем»: опечатка в нике не должна выпустить сборку на всех."""
    names = [n.strip().lstrip("@").lower() for n in re.split(r"[\s,;]+", raw or "") if n.strip().lstrip("@")]
    if not names:
        return None
    if len(names) > AUDIENCE_MAX:
        raise BuildError("bad_audience")
    ids: list[str] = []
    for name in names:
        # сначала логин, потом @username: у одного логин `bob`, у другого ник `bob` — берём того, чей логин
        r = (con.execute("SELECT id FROM users WHERE lower(login) = ?", (name,)).fetchone()
             or con.execute("SELECT id FROM users WHERE lower(username) = ?", (name,)).fetchone())
        if r is None:
            raise BuildError("bad_audience")
        if r[0] not in ids:
            ids.append(r[0])
    return ids


def parse_audience(con: sqlite3.Connection, raw: str | None) -> tuple[list[str] | None, int | None, bool]:
    """«Кому» у сборки: логины / `@username`, по желанию один процент `25%` (1…99) — доля людей канала — и слово `deep`
    (без учёта регистра) — подписчики Sonar Deep. → (id людей, процент, deep)."""
    tokens = [t for t in re.split(r"[\s,;]+", raw or "") if t]
    deep = any(t.lower() == "deep" for t in tokens)
    tokens = [t for t in tokens if t.lower() != "deep"]
    percents = [m for m in (PERCENT_RE.match(t) for t in tokens) if m]
    if len(percents) > 1:
        raise BuildError("bad_audience")
    percent = int(percents[0].group(1)) if percents else None
    if percent is not None and not ROLLOUT_MIN <= percent <= ROLLOUT_MAX:
        raise BuildError("bad_audience")
    names = " ".join(t for t in tokens if not PERCENT_RE.match(t))
    return resolve_audience(con, names), percent, deep


def deep_user_ids(con: sqlite3.Connection) -> list[str]:
    """Все, у кого Sonar Deep действует сейчас (своя подписка или место)."""
    return sorted(subs.all_deep_ids(con))


def recipient_ids(con: sqlite3.Connection, b: Build) -> list[str] | None:
    """Кому разослать о выходе: `None` — всем; иначе люди сборки, попавшие в процент и (у сборки для Deep) подписчики Deep."""
    if b.audience is None and b.rollout is None and not b.deep:
        return None
    ids = list(b.audience or ())
    if b.rollout is not None:
        ids += [r[0] for r in con.execute("SELECT id FROM users")
                if r[0] not in ids and in_rollout(b.platform, r[0], b.rollout)]
    if b.deep:
        ids += [i for i in deep_user_ids(con) if i not in ids]
    return ids


def audience_label(con: sqlite3.Connection, b: Build) -> str:
    """Значение поля «Кому» в админке: логины, процент и `deep`."""
    return " ".join([*audience_names(con, b), *([f"{b.rollout}%"] if b.rollout is not None else []),
                     *(["deep"] if b.deep else [])])


def audience_names(con: sqlite3.Connection, b: Build) -> list[str]:
    if not b.audience:
        return []
    marks = ",".join("?" * len(b.audience))
    by_id = {r[0]: r[1] for r in con.execute(f"SELECT id, login FROM users WHERE id IN ({marks})", b.audience)}
    return [by_id.get(i, "?") for i in b.audience]


def configure(con: sqlite3.Connection, build_id: int, audience: list[str] | None, minimum: str | None,
              rollout: int | None = None, deep: bool = False) -> Build:
    b = get(con, build_id)
    if b is None:
        raise BuildError("no_build")
    if is_paused(con, build_id):
        raise BuildError("paused")
    minimum = clean_minimum(b.platform, minimum)
    with tx(con):
        con.execute("UPDATE builds SET audience_json = ?, minimum = ? WHERE id = ?",
                    (_audience_json(audience, rollout, deep), minimum, build_id))
    b = get(con, build_id)
    assert b is not None
    return b


def _link_or_copy(src: Path, dst: Path) -> None:
    """Жёсткая ссылка — тот же файл без второго места на диске (2 ГБ на всё); не вышло — копия."""
    dst.unlink(missing_ok=True)
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def open_to_all(con: sqlite3.Connection, build_id: int) -> Build:
    """Релизную сборку с аудиторией (Deep, люди, процент) — открыть всем; «обязательность» остаётся. Не релиз — `not_release`."""
    b = get(con, build_id)
    if b is None or b.revoked:
        raise BuildError("no_build")
    if b.channel != "release":
        raise BuildError("not_release")
    if is_paused(con, build_id):
        raise BuildError("paused")
    with tx(con):
        con.execute("UPDATE builds SET audience_json = NULL WHERE id = ?", (build_id,))
    out = get(con, build_id)
    assert out is not None
    return out


def promote(con: sqlite3.Connection, data_dir: Path, build_id: int, admin: str, target: str = "release",
            deep: bool = False, *, tester_audience: list[str] | None = None, prune_after: bool = True) -> Build:
    """Сборку — выше по каналам: dev → beta, dev → release, beta → release. Те же файлы (жёсткие ссылки), описание и
    «обязательность», аудитория — все. Понижение и тот же канал — `bad_target`. Без `target` — в релиз (прежняя
    кнопка «Бета → релиз»). `deep=True` и релиз — выпуск только подписчикам Deep (потом `open_to_all`)."""
    b = get(con, build_id)
    if b is None or b.revoked:
        raise BuildError("no_build")
    if is_paused(con, build_id):
        raise BuildError("paused")
    if target not in RANK or RANK[target] >= RANK[b.channel]:
        raise BuildError("bad_target")
    if tester_audience is not None and (target != "beta" or not tester_audience):
        raise BuildError("bad_audience")  # empty is never an unrestricted private grant
    existing = pinned(con, b.platform, target, b.tag, any_state=True)
    if existing is not None and is_paused(con, existing.id):
        raise BuildError("paused")   # перенос перезаписал бы сборку на паузе в целевом канале
    src = build_dir(data_dir, b.channel, b.platform, b.tag)
    if not (src / FILES[b.platform]).is_file():
        raise BuildError("no_file")
    dst = build_dir(data_dir, target, b.platform, b.tag)
    dst.mkdir(parents=True, exist_ok=True)
    for f in src.iterdir():
        if f.is_file():
            _link_or_copy(f, dst / f.name)
    rel = f"{target}/{b.platform}/{b.tag}/{FILES[b.platform]}"
    audience_json = _audience_json(tester_audience, None)
    if deep and target == "release":
        old = pinned(con, b.platform, "release", b.tag)
        if old is not None and visible_to(old, None):
            raise BuildError("already_public")   # уже у всех — Deep её не сузит; «Отозвать» — в админке
        audience_json = _audience_json(None, None, True)
    with tx(con):
        con.execute(
            "INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
            "published_at, published_by, audience_json, minimum) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            "ON CONFLICT (platform, channel, tag) DO UPDATE SET notes_json = excluded.notes_json, "
            "published_at = excluded.published_at, signature = excluded.signature, file = excluded.file, size = excluded.size, sha256 = excluded.sha256, "
            "published_by = excluded.published_by, revoked = 0, audience_json = excluded.audience_json, minimum = excluded.minimum",
            (b.platform, target, b.tag, b.version, b.build, json.dumps(b.notes, ensure_ascii=False), b.signature, rel,
             b.size, b.sha256, b.published_at, admin, audience_json, b.minimum))
    if prune_after:
        prune(con, data_dir, b.platform, target, published_tag=b.tag)
    out = pinned(con, b.platform, target, b.tag)
    assert out is not None
    return out


# «Что нового» беты (FIXES Э5б §3.9): заголовки коммитов без `fix:` / `feat(scope):`, без служебных, не больше пяти.
NOTES_ITEMS = 5
SECTION_ITEMS = 8   # пунктов в разделе `commit_sections`
# только известные типы: «Spotify: ссылки в поиске» — не тип коммита
_COMMIT_TYPE = re.compile(
    r"^(feat|fix|perf|revert|docs|test|tests|chore|ci|build|style|refactor|ui|change|remove)(?:\(([^)]*)\))?!?:\s*", re.I)
_SERVICE_TYPES = {"docs", "test", "tests", "chore", "ci", "build", "style", "refactor"}
# тип коммита → раздел «Что нового» (docs, test, chore, ci, build, refactor, style — служебные, как у клиентов)
_COMMIT_SECTION = {"feat": "added", "fix": "fixed", "perf": "changed", "ui": "changed", "change": "changed",
                   "remove": "removed", "revert": "removed"}
_REMOVAL_TEXT = re.compile(r"^(?:убрал\w*|убран[оы]?|удалил\w*|удален[оы]|удалён)\b", re.I)   # не «удалось», не «удалённые треки»
# в scope коммита платформы клиентов; scope чужой платформы или серверный/сайтовый — не для патчноута этой платформы
_PLATFORM_SCOPES = {"macos": {"macos", "mac", "pc", "desktop", "tauri"}, "windows": {"windows", "win", "pc", "desktop", "tauri"}, "ios": {"ios", "iphone"}, "android": {"android"}}
_OTHER_SCOPES = {"server", "bot", "site", "admin", "ci", "api", "backend", "web"}


def _service(text: str, kind: str | None) -> bool:
    """Служебная строка: тип без пользы для человека, `[skip ci]`, слияние, правки по ревью."""
    low = text.lower()
    return (kind or "") in _SERVICE_TYPES or "[skip ci]" in low or low.startswith("merge ") or "правки ревью" in low


def _capital(text: str) -> str:
    # заглавная — только у обычного слова: «iPhone …» не превращать в «IPhone …»
    if text[0].islower() and not (len(text) > 1 and text[1].isupper()):
        return text[0].upper() + text[1:]
    return text


def _foreign_scope(scope: str | None, platform: str) -> bool:
    """Scope коммита не про `platform`: чужая платформа или сервер / сайт / бот / админка / CI. Свой scope перевешивает."""
    tokens = {t for t in re.split(r"[\s,/+&|]+", (scope or "").lower()) if t}
    if tokens & _PLATFORM_SCOPES.get(platform, set()):
        return False
    return bool(tokens & (_OTHER_SCOPES | set().union(*_PLATFORM_SCOPES.values())))


def commit_sections(body: str, platform: str) -> dict[str, list[str]]:
    """Тело релиза CI → разделы `added` / `changed` / `fixed` / `removed` для `platform`. Берутся только строки «- …»:
    вступление («Ставится через ESign …») отбрасывается. Тип коммита → раздел (`_COMMIT_SECTION`; refactor и style — служебные); строка без типа — в «Изменено»;
    служебные (`_service`), чужие по scope и повторы — вон; «убрал / удалил …» — в «Удалено». Не больше `SECTION_ITEMS` на раздел.
    Нет ни одной строки с типом коммита (описание из `changelog.json`) — `{}`."""
    out: dict[str, list[str]] = {"added": [], "changed": [], "fixed": [], "removed": []}
    typed = False
    for raw in _plain(body).splitlines():
        line = raw.strip()
        if not line.startswith("- "):
            continue
        text = line[2:].strip()
        match = _COMMIT_TYPE.match(text)
        kind = match.group(1).lower() if match else None
        typed = typed or match is not None
        if _service(text, None) or (kind is not None and kind not in _COMMIT_SECTION):
            continue
        if match and _foreign_scope(match.group(2), platform):
            continue
        text = text[match.end():].strip() if match else text
        if not text:
            continue
        section = _COMMIT_SECTION.get(kind or "", "changed")
        if section != "fixed" and _REMOVAL_TEXT.match(text):
            section = "removed"
        text = _capital(text)
        if text not in out[section] and len(out[section]) < SECTION_ITEMS:
            out[section].append(text)
    return {k: v for k, v in out.items() if v} if typed else {}


def beta_lines(body: str) -> list[str]:
    """Строки «- …» тела релиза CI → человеческий список: без типа коммита, без служебных, без повторов, ≤ 5.
    Остальное тело (как ставить через ESign и т. п.) — не для приложения: инструкция живёт на сайте."""
    out: list[str] = []
    for raw in body.splitlines():
        line = raw.strip()
        if not line.startswith("- "):
            continue
        text = line[2:].strip()
        match = _COMMIT_TYPE.match(text)
        kind = match.group(1).lower() if match else None
        if _service(text, kind):
            continue
        text = text[match.end():].strip() if match else text
        if not text:
            continue
        text = _capital(text)
        if text not in out:
            out.append(text)
        if len(out) == NOTES_ITEMS:
            break
    return out


# порядок разделов в тексте описания сборки CI и их заголовки (их разбирает `_parse_notes`)
_SECTION_TITLES = (("added", "Добавлено"), ("fixed", "Исправлено"), ("changed", "Изменено"), ("removed", "Удалено"))


def _titled(sections: dict[str, list[str]]) -> str:
    return "\n\n".join(f"{title}:\n" + "\n".join(f"- {x}" for x in sections[kind])
                       for kind, title in _SECTION_TITLES if sections.get(kind))


def _cut(text: str, limit: int = NOTES_MAX) -> str:
    """Обрезка до `limit` по границе строки (нет перевода строки — по пробелу), не посреди слова."""
    if len(text) <= limit:
        return text
    head = text[:limit]
    if text[limit] in "\n ":
        return head.rstrip()   # граница пришлась ровно на разрыв
    for sep in ("\n", " "):
        if sep in head:
            return head[:head.rindex(sep)].rstrip()
    return head


def ci_notes(release: dict) -> dict[str, str]:
    """Описание сборки, объявленной CI. Тело из заголовков коммитов (есть строки `- fix: …`) — разделы «Добавлено: / Исправлено: /
    Изменено: / Удалено:» этой платформы (`commit_sections`, платформа — из `tag_name`), чтобы `note_sections` и ленты
    `<канал>.json` разбирали их по заголовкам. Все коммиты чужие по scope — разделов нет, остаётся название релиза; тег не
    распознан — плоский список `beta_lines`. Описание крупной версии из `changelog.json` (строки без типа коммита) — как есть;
    пусто — название релиза. Русский и английский одинаковые — правятся в админке."""
    raw = (release.get("body") or "").strip()
    commits = any(_COMMIT_TYPE.match(line.strip()[2:].strip()) for line in raw.splitlines() if line.strip().startswith("- "))
    if commits:
        tag = release.get("tag_name") or ""
        if TAG_RE.match(tag):
            body = _titled(commit_sections(raw[:NOTES_MAX * 4], platform_of(tag)))
        else:
            body = "\n".join(f"- {x}" for x in beta_lines(raw[:NOTES_MAX * 4]))
    else:
        body = raw
    body = _cut(body) or (release.get("name") or release.get("tag_name") or "Sonar")
    return {"ru": body, "en": body}
