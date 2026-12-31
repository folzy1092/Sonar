"""Apple Music metadata only, via an explicitly authorized official MusicKit catalog.

No audio, previews, Music User Token, playback, credential harvesting or scraping.
The server-owned developer token is used only when the owner explicitly enables
authorized catalog access. Without authorization, fail closed (including playlist
links) rather than expanding the historical desktop HTML scraper.
"""
from __future__ import annotations

import asyncio
import json
import os
import re
from urllib.parse import parse_qsl, unquote, urlsplit

import aiohttp

API_ORIGIN = "https://api.music.apple.com"
PUBLIC_ORIGIN = "https://music.apple.com"
MAX_BODY = 4 * 1024 * 1024
MAX_TRACKS = 2_000
MAX_PAGES = 30
TIMEOUT = aiohttp.ClientTimeout(total=12)
TOTAL_TIMEOUT = 35
USER_AGENT = "Sonar/1.2 (metadata import)"
STOREFRONT = re.compile(r"[a-z]{2}")
TRACK_ID = re.compile(r"[0-9]{1,24}")
PLAYLIST_ID = re.compile(r"pl\.[a-zA-Z0-9._-]{1,160}")


class AppleCatalogError(ValueError):
    """Stable code only; response bodies and credentials must never be shown."""
    def __init__(self, code: str):
        self.code = code
        super().__init__(code)


def configured_developer_token() -> str:
    # No token minting, file access or scraping of Apple's website credentials.
    if os.getenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", "").strip().lower() not in ("1", "true", "yes", "on"):
        return ""
    raw = os.getenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", "").strip()
    return raw if 1 <= len(raw) <= 8192 and re.fullmatch(r"[A-Za-z0-9._-]+", raw) else ""


def capabilities() -> dict:
    enabled = bool(configured_developer_token())
    return {"source": "apple", "catalog": enabled, "import": enabled, "playback": False}


def _string(value, size=300) -> str:
    if not isinstance(value, str):
        return ""
    return " ".join(value.split())[:size]


def _object(value) -> dict:
    return value if isinstance(value, dict) else {}


def _array(value) -> list:
    return value if isinstance(value, list) else []


def _integer(value, fallback=0) -> int:
    return value if type(value) is int and 0 <= value <= 2**31 - 1 else fallback


def _storefront(value) -> str:
    if not isinstance(value, str) or not STOREFRONT.fullmatch(value.lower()):
        raise AppleCatalogError("invalid_storefront")
    return value.lower()


def parse_collection_link(url: str) -> tuple[str, str, str, str]:
    """Only a canonical public playlist/album URL on Apple's known HTTPS origin."""
    if not isinstance(url, str) or not 1 <= len(url) <= 2048 or any(ord(c) < 33 or ord(c) == 127 for c in url):
        raise AppleCatalogError("invalid_link")
    try:
        parsed = urlsplit(url)
    except ValueError:
        raise AppleCatalogError("invalid_link") from None
    if parsed.scheme != "https" or parsed.netloc.lower() != "music.apple.com":
        raise AppleCatalogError("invalid_link")
    parts = parsed.path.strip("/").split("/")
    if len(parts) != 4:
        raise AppleCatalogError("invalid_link")
    storefront, kind, slug, item_id = parts
    decoded_slug = unquote(slug)
    if (not slug or len(slug) > 1024 or any(c in decoded_slug for c in ("/", "\\", "?", "#"))
            or decoded_slug in (".", "..") or any(ord(c) < 32 or ord(c) == 127 for c in decoded_slug)):
        raise AppleCatalogError("invalid_link")
    try:
        song_link = kind == "album" and any(k == "i" for k, _ in parse_qsl(parsed.query, max_num_fields=40))
    except ValueError:
        raise AppleCatalogError("invalid_link") from None
    if kind not in ("album", "playlist") or song_link:
        raise AppleCatalogError("invalid_link")
    if not (TRACK_ID if kind == "album" else PLAYLIST_ID).fullmatch(item_id):
        raise AppleCatalogError("invalid_link")
    storefront = _storefront(storefront)
    return storefront, kind, item_id, f"{PUBLIC_ORIGIN}/{storefront}/{kind}/{slug}/{item_id}"


def _cover(value) -> str | None:
    art = _object(value)
    url = _object(art.get("dictionary")).get("url") or art.get("url")
    if not isinstance(url, str) or len(url) > 2048:
        return None
    url = url.replace("{w}", "600").replace("{h}", "600").replace("{f}", "jpg")
    try:
        parsed = urlsplit(url)
    except ValueError:
        return None
    if parsed.scheme != "https" or not re.fullmatch(r"[a-z0-9-]+\.mzstatic\.com", parsed.netloc.lower()):
        return None
    return url if not any(ord(c) < 33 or ord(c) == 127 for c in url) and "{" not in url and "}" not in url else None


def _track(track_id, title, artist, duration, artwork, url=None) -> dict | None:
    title, artist = _string(title), _string(artist)
    if not isinstance(track_id, str) or not TRACK_ID.fullmatch(track_id) or not title:
        return None
    return {"id": track_id, "title": title, "artist": artist, "duration_ms": _integer(duration),
            "cover_url": artwork, "url": url}


def _collection(kind, title, owner, cover, tracks, count, complete):
    return {"provider": "apple", "album": kind == "album", "title": title, "owner": owner, "cover_url": cover,
            "total": count, "tracks": tracks, "complete": complete}


def _track_url(value) -> str | None:
    if not isinstance(value, str) or len(value) > 2048 or any(ord(c) < 33 or ord(c) == 127 for c in value):
        return None
    try:
        parsed = urlsplit(value)
    except ValueError:
        return None
    if (parsed.scheme != "https" or parsed.netloc.lower() != "music.apple.com"
            or not re.match(r"^/[a-z]{2}/(?:album|song)/", parsed.path)):
        return None
    return value


def _api_track(value) -> dict | None:
    entry = _object(value)
    if entry.get("type") != "songs":
        return None
    attr = _object(entry.get("attributes"))
    return _track(entry.get("id"), attr.get("name"), attr.get("artistName"), attr.get("durationInMillis"),
                  _cover(attr.get("artwork")), _track_url(attr.get("url")))


async def _body(session, url, *, token=None, params=None, public=False) -> bytes:
    if not public and (not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,8192}", token)):
        raise AppleCatalogError("not_configured")
    headers = {"Accept": "application/json", "User-Agent": USER_AGENT, "Accept-Language": "en"}
    if not public:
        headers["Authorization"] = f"Bearer {token}"
    try:
        async with session.get(url, params=params, headers=headers, allow_redirects=False, timeout=TIMEOUT) as res:
            if res.status in (401, 403):
                raise AppleCatalogError("authorization_failed")
            if res.status == 404:
                raise AppleCatalogError("not_found")
            if res.status == 429:
                raise AppleCatalogError("rate_limited")
            if not 200 <= res.status < 300:
                raise AppleCatalogError("upstream_error")
            data = bytearray()
            async for chunk in res.content.iter_chunked(64 * 1024):
                data.extend(chunk)
                if len(data) > MAX_BODY:
                    raise AppleCatalogError("response_too_large")
            return bytes(data)
    except (aiohttp.ClientError, TimeoutError, UnicodeError):
        raise AppleCatalogError("unavailable") from None


async def _get_json(session, url, token, *, params=None, public=False) -> dict:
    try:
        body = await (_body(session, url, params=params, public=True) if public
                      else _body(session, url, token=token, params=params))
        result = json.loads(body)
    except (ValueError, UnicodeError, RecursionError) as err:
        if isinstance(err, AppleCatalogError):
            raise
        raise AppleCatalogError("invalid_metadata") from None
    if not isinstance(result, dict):
        raise AppleCatalogError("invalid_metadata")
    return result


async def search(query: str, *, developer_token: str | None = None, storefront: str = "us", limit: int = 25,
                 session=None) -> list[dict]:
    token = configured_developer_token() if developer_token is None else developer_token
    if not token:
        raise AppleCatalogError("not_configured")
    storefront = _storefront(storefront)
    if not isinstance(query, str) or not query.strip() or len(query) > 200 or type(limit) is not int or not 1 <= limit <= 25:
        raise AppleCatalogError("invalid_query")
    if session is None:
        async with aiohttp.ClientSession(trust_env=False, cookie_jar=aiohttp.DummyCookieJar()) as client:
            return await search(query, developer_token=token, storefront=storefront, limit=limit, session=client)
    data = await _get_json(session, f"{API_ORIGIN}/v1/catalog/{storefront}/search", token,
                           params={"term": query.strip(), "types": "songs", "limit": limit})
    if not isinstance(data.get("results"), dict):
        raise AppleCatalogError("invalid_metadata")
    # Apple can omit a result group when it has no matches. When present it must
    # be an object with the documented required data array, even if it is empty.
    if "songs" not in data["results"]:
        return []
    result = data["results"]["songs"]
    if not isinstance(result, dict) or not isinstance(result.get("data"), list):
        raise AppleCatalogError("invalid_metadata")
    tracks = [track for value in result["data"][:limit] if (track := _api_track(value)) is not None]
    if result["data"] and not tracks:
        raise AppleCatalogError("invalid_metadata")
    return tracks


def _pagination(next_url, expected_path):
    # Apple returns relative next links. Do not follow external, redirected or
    # unrelated paths, and do not forward Authorization outside the fixed host.
    if not isinstance(next_url, str) or len(next_url) > 2048:
        raise AppleCatalogError("invalid_metadata")
    try:
        parsed = urlsplit(next_url)
    except ValueError:
        raise AppleCatalogError("invalid_metadata") from None
    if parsed.scheme or parsed.netloc or parsed.path != expected_path or parsed.fragment or not parsed.query:
        raise AppleCatalogError("invalid_metadata")
    return API_ORIGIN + next_url


async def _official_collection(session, storefront, kind, item_id, token):
    path = f"/v1/catalog/{storefront}/{kind}s/{item_id}"
    data = await _get_json(session, API_ORIGIN + path, token)
    root = _array(data.get("data"))
    item = _object(root[0]) if len(root) == 1 else {}
    if item.get("type") != f"{kind}s" or item.get("id") != item_id:
        raise AppleCatalogError("not_found")
    attr = _object(item.get("attributes"))
    title = _string(attr.get("name"))
    if not title:
        raise AppleCatalogError("invalid_metadata")
    tracks_data = _object(_object(item.get("relationships")).get("tracks"))
    if "data" not in tracks_data:
        tracks_data = await _get_json(session, API_ORIGIN + path + "/tracks", token)
    tracks, seen_pages = [], set()
    missing = 0
    rows = 0
    next_url = None
    for page_index in range(MAX_PAGES):
        if not isinstance(tracks_data.get("data"), list):
            raise AppleCatalogError("invalid_metadata")
        for entry in tracks_data["data"]:
            rows += 1
            if len(tracks) >= MAX_TRACKS:
                break
            if (track := _api_track(entry)) is not None:
                tracks.append(track)
            else:
                missing += 1
        next_url = tracks_data.get("next")
        if next_url is not None and not isinstance(next_url, str):
            raise AppleCatalogError("invalid_metadata")
        if not next_url or len(tracks) >= MAX_TRACKS or page_index + 1 == MAX_PAGES:
            break
        url = _pagination(next_url, path + "/tracks")
        if url in seen_pages:
            raise AppleCatalogError("invalid_metadata")
        seen_pages.add(url)
        tracks_data = await _get_json(session, url, token)
    count = max(_integer(attr.get("trackCount"), rows), rows)
    complete = not next_url and missing == 0 and count == len(tracks) and rows == len(tracks)
    return _collection(kind, title, _string(attr.get("curatorName") or attr.get("artistName")), _cover(attr.get("artwork")),
                       tracks, count, complete)


async def import_collection(url: str, *, developer_token: str | None = None, session=None) -> dict:
    storefront, kind, item_id, public_url = parse_collection_link(url)
    token = configured_developer_token() if developer_token is None else developer_token
    if not token:
        raise AppleCatalogError("not_configured")
    if session is None:
        async with aiohttp.ClientSession(trust_env=False, cookie_jar=aiohttp.DummyCookieJar()) as client:
            return await import_collection(url, developer_token=token, session=client)
    try:
        async with asyncio.timeout(TOTAL_TIMEOUT):
            result = await _official_collection(session, storefront, kind, item_id, token)
            return dict(result, source=public_url)
    except (TimeoutError, UnicodeError):
        raise AppleCatalogError("unavailable") from None
