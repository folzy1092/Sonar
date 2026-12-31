"""Read-only Deezer catalog for deployments with approved metadata and matching access."""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import os
import re
from urllib.parse import urlsplit

import aiohttp

from . import catalog_apple as common

HOSTS = frozenset({"deezer.com", "www.deezer.com"})
MAX_LINK_LENGTH = 2048
MAX_ID = (1 << 63) - 1
APPROVAL_REQUIRED = "provider_approval_required"
KINDS = frozenset({"track", "album", "artist", "playlist"})
API = "https://api.deezer.com"
PAGE = 100
MAX_TRACKS = 2_000
_PATH = re.compile(r"/(?:[a-z]{2}(?:-[a-z]{2})?/)?(track|album|artist|playlist)/([1-9][0-9]{0,18})/?", re.I | re.ASCII)


class DeezerCatalogUnavailable(RuntimeError):
    """Stable error code, independent of user input and vendor responses."""

    code = APPROVAL_REQUIRED

    def __init__(self) -> None:
        super().__init__(self.code)


@dataclass(frozen=True, slots=True)
class DeezerExternalLink:
    kind: str
    id: str

    @property
    def url(self) -> str:
        return f"https://www.deezer.com/{self.kind}/{self.id}"


def parse_external_link(value: object) -> DeezerExternalLink | None:
    """Validate an explicit consumer link; never fetch or resolve it server-side.

    Localized paths are accepted; query and fragment are discarded to avoid
    forwarding tracking/auth parameters. A syntactically valid link is *not*
    evidence of existence, public visibility, availability, or playability.
    Only HTTP(S) consumer hosts with HTTPS are allowed; no host aliases,
    credentials, ports, percent-encoded paths, or short links are resolved.
    """
    if not isinstance(value, str) or not value or len(value) > MAX_LINK_LENGTH:
        return None
    # urlsplit removes some control characters before parsing, so reject upfront.
    if not value.isascii() or any(ord(c) <= 32 or ord(c) == 127 for c in value) or "\\" in value:
        return None
    try:
        parsed = urlsplit(value)
        if parsed.scheme != "https" or parsed.netloc.lower() not in HOSTS:
            return None
    except ValueError:
        return None
    match = _PATH.fullmatch(parsed.path)
    if match is None:
        return None
    kind, identifier = match.groups()
    if int(identifier) > MAX_ID:
        return None
    return DeezerExternalLink(kind.lower(), identifier)


def approved() -> bool:
    # Set only when Deezer has approved this deployment's metadata, import and matching use.
    return os.environ.get("SONAR_DEEZER_CATALOG_APPROVED") == "1"


def capabilities() -> dict[str, bool | str | None]:
    enabled = approved()
    return {"external_link": True, "search": enabled, "playlist_import": enabled,
            "login": False, "playback": False, "reason": None if enabled else APPROVAL_REQUIRED}


def _id(value) -> str:
    if type(value) is int and 0 < value <= MAX_ID:
        return str(value)
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,18}", value) and int(value) <= MAX_ID:
        return value
    return ""


def _entry(raw, kind):
    row = common._object(raw)
    identifier = _id(row.get("id"))
    title = common._string(row.get("name" if kind == "artist" else "title"))
    if not identifier or not title:
        return None
    artist = common._object(row.get("artist"))
    creator = common._object(row.get("creator"))
    credit = common._string(artist.get("name") or creator.get("name"))
    if kind == "track" and not credit:
        return None
    duration = common._integer(row.get("duration"))
    return {"id": identifier, "title": title, "artist": credit,
            "duration_ms": duration * 1_000 if duration <= 86_400 else 0,
            "cover_url": None, "url": DeezerExternalLink(kind, identifier).url}


async def _get(session, path, *, params=None):
    raw = await common._get_json(session, API + path, None, params=params, public=True)
    if "error" in raw:
        error = common._integer(common._object(raw["error"]).get("code"))
        raise common.AppleCatalogError({4: "rate_limited", 800: "not_found", 100: "authorization_failed"}.get(error, "unavailable"))
    return raw


def _rows(raw, kind, limit):
    rows = raw.get("data")
    if not isinstance(rows, list) or len(rows) > limit:
        raise common.AppleCatalogError("invalid_metadata")
    return [entry for row in rows if (entry := _entry(row, kind)) is not None]


async def search(query: str, *, kind: str = "track", limit: int = 25, session=None):
    if not approved():
        raise DeezerCatalogUnavailable()
    if kind not in KINDS or not isinstance(query, str) or not query.strip() or len(query) > 200 or type(limit) is not int or not 1 <= limit <= 25:
        raise common.AppleCatalogError("invalid_query")
    if session is None:
        async with aiohttp.ClientSession(trust_env=False, cookie_jar=aiohttp.DummyCookieJar()) as client:
            return await search(query, kind=kind, limit=limit, session=client)
    return _rows(await _get(session, f"/search/{kind}", params={"q": query.strip(), "limit": limit}), kind, limit)


async def lookup(link: DeezerExternalLink, *, session=None):
    if not approved():
        raise DeezerCatalogUnavailable()
    if link.kind not in KINDS or _id(link.id) != link.id:
        raise common.AppleCatalogError("invalid_link")
    if session is None:
        async with aiohttp.ClientSession(trust_env=False, cookie_jar=aiohttp.DummyCookieJar()) as client:
            async with asyncio.timeout(common.TOTAL_TIMEOUT):
                return await lookup(link, session=client)
    path = f"/{link.kind}/{link.id}"
    raw = await _get(session, path)
    item = _entry(raw, link.kind)
    if item is None or item["id"] != link.id:
        raise common.AppleCatalogError("invalid_metadata")
    if link.kind == "playlist" and raw.get("public") is not True:
        raise common.AppleCatalogError("not_found")
    if link.kind == "artist":
        albums = await _get(session, path + "/albums", params={"limit": PAGE})
        return {**item, "albums": _rows(albums, "album", PAGE)}
    if link.kind == "track":
        return {**item, "tracks": [item], "total": 1, "complete": True}
    tracks = []
    total = common._integer(raw.get("nb_tracks"))
    for offset in range(0, MAX_TRACKS, PAGE):
        part = await _get(session, path + "/tracks", params={"limit": PAGE, "index": offset})
        rows = _rows(part, "track", PAGE)
        tracks.extend(rows)
        total = max(total, common._integer(part.get("total")))
        # The provider's next URL is never followed.
        if not part.get("next") or (total and offset + PAGE >= total):
            break
    return {**item, "tracks": tracks, "total": max(total, len(tracks)),
            "complete": not bool(part.get("next")) and (not total or len(tracks) == total)}


async def import_playlist(url: str):
    if not approved():
        raise DeezerCatalogUnavailable()
    link = parse_external_link(url)
    if link is None or link.kind == "artist":
        raise common.AppleCatalogError("invalid_link")
    result = await lookup(link)
    return {"provider": "deezer", "source": link.url, "album": link.kind == "album", "title": result["title"],
            "owner": result["artist"], "cover_url": None, "tracks": result["tracks"],
            "total": result["total"], "complete": result["complete"]}
