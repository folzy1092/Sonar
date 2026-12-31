"""Authenticated, read-only collection metadata. Never a media or general URL proxy."""
from __future__ import annotations

import json
import re
import time
from collections import Counter, deque
from contextlib import contextmanager
from threading import Lock
from urllib.parse import parse_qs, unquote, urlsplit

from fastapi import APIRouter, Depends, Request, Response

from .. import catalog_apple as apple, catalog_deezer as deezer, catalog_itunes as itunes, catalog_vk as vk
from ..sessions import Session
from .deps import session
from .errors import ApiError

router = APIRouter(prefix="/catalog", tags=["catalog"])
NO_STORE = {"Cache-Control": "no-store"}


class CatalogBudget:
    """One budget per server process. Bound upstream work, without queuing network requests."""
    def __init__(self, *, account=10, global_limit=60, simultaneous=3, window=60, clock=time.monotonic):
        self.account, self.global_limit, self.simultaneous = account, global_limit, simultaneous
        self.window, self.clock = window, clock
        self.history = deque()
        self.by_user = Counter()
        self.active = set()
        self.lock = Lock()

    @contextmanager
    def reserve(self, user_id: str):
        with self.lock:
            now = self.clock()
            while self.history and self.history[0][0] <= now - self.window:
                _, old = self.history.popleft()
                self.by_user[old] -= 1
                if not self.by_user[old]:
                    del self.by_user[old]
            if (len(self.history) >= self.global_limit or self.by_user[user_id] >= self.account
                    or len(self.active) >= self.simultaneous or user_id in self.active):
                raise ApiError(429, "too_many", "Слишком много запросов к каталогу. Попробуй позже.",
                               {**NO_STORE, "Retry-After": str(self.window)})
            self.history.append((now, user_id))
            self.by_user[user_id] += 1
            self.active.add(user_id)
        try:
            yield
        finally:
            with self.lock:
                self.active.remove(user_id)


async def _auth(request: Request) -> Session:
    try:
        return await session(request)
    except ApiError as exc:
        if exc.status != 401:  # Keep the existing account-ban semantics.
            raise
        raise ApiError(401, "auth_required", "Войди в Sonar, чтобы открыть каталог.", NO_STORE) from None


def _invalid():
    return ApiError(400, "invalid_link", "Нужна публичная ссылка на альбом или плейлист.", NO_STORE)


def _unavailable(reason: str):
    return ApiError(503, "catalog_unavailable", "Каталог сейчас недоступен.", NO_STORE, {"reason": reason})


def _invalid_response():
    return ApiError(502, "invalid_response", "Не удалось прочитать ответ каталога.", NO_STORE)


def _apple_error(exc: apple.AppleCatalogError) -> ApiError:
    if exc.code in ("invalid_link", "invalid_storefront"):
        return _invalid()
    if exc.code == "invalid_query":
        return ApiError(400, "invalid_query", "Проверь параметры поиска.", NO_STORE)
    if exc.code in ("invalid_metadata", "response_too_large"):
        return _invalid_response()
    # Provider authorization does not mean the user's Sonar account is logged out.
    return _unavailable({"not_configured": "catalog_not_configured", "authorization_failed": "provider_authorization",
                         "not_found": "collection_not_available", "rate_limited": "provider_rate_limit"
                         }.get(exc.code, "upstream_unavailable"))


def _strict_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError()
        result[key] = value
    return result


async def _body(request: Request, allowed: set[str], error: ApiError) -> dict:
    try:
        body = json.loads(await request.body(), object_pairs_hook=_strict_object)
    except (ValueError, UnicodeError, RecursionError):
        raise error from None
    if not isinstance(body, dict) or set(body) - allowed:
        raise error
    return body


def _caps():
    a, d, v = apple.capabilities(), deezer.capabilities(), vk.capabilities()
    return {"providers": {
        "apple": {"itunes": True, "external_link": True, "playlist_import": a["catalog"] and a["import"], "search": a["catalog"],
                  "login": False, "playback": False, "reason": None if a["catalog"] else "catalog_not_configured"},
        "deezer": {k: d[k] for k in ("external_link", "playlist_import", "search", "login", "playback", "reason")},
        "vk": {"external_link": v["external_links"], "playlist_import": v["catalog_import_by_link"],
               "search": v["catalog_search"], "login": v["authorization"], "playback": v["playback"],
               "reason": v["reason"]},
    }}


@router.get("/capabilities")
async def capabilities(response: Response, _: Session = Depends(_auth)):
    response.headers.update(NO_STORE)
    return _caps()


def _text(value, required=False):
    if (not isinstance(value, str) or len(value) > 300 or required and not value.strip()
            or any(ord(char) < 32 or ord(char) == 127 or 0xD800 <= ord(char) <= 0xDFFF for char in value)):
        raise _invalid_response()
    return value


def _image(value):
    # The optional image field never exposes untrusted query data or arbitrary media.
    if value is None:
        return None
    try:
        p = urlsplit(value) if isinstance(value, str) and len(value) <= 2048 else None
    except ValueError:
        return None
    if (not p or p.scheme != "https" or not re.fullmatch(r"[a-z0-9-]+\.mzstatic\.com", p.netloc)
            or not re.search(r"\.(?:png|jpe?g|webp|avif)$", p.path, re.I)
            or any(ord(c) < 33 or ord(c) == 127 or 0xD800 <= ord(c) <= 0xDFFF or c == "\\" for c in value)):
        return None
    return p._replace(query="", fragment="").geturl()


def _track_link(value, track_id):
    # Return the provider's metadata page, not an audio/preview URL. Apple album URLs can
    # identify a track with ?i=<song-id>. Do not pass through arbitrary query parameters.
    if not isinstance(value, str) or len(value) > 2048:
        return None
    try:
        p = urlsplit(value)
        query = parse_qs(p.query, max_num_fields=16)
    except ValueError:
        return None
    if (p.scheme != "https" or p.netloc != "music.apple.com" or
            any(ord(c) < 33 or ord(c) == 127 or 0xD800 <= ord(c) <= 0xDFFF for c in value)):
        return None
    m = re.fullmatch(r"/[a-z]{2}/(album|song)/(?:([^/]+)/)?([0-9]{1,24})/?", p.path)
    if not m:
        return None
    slug = unquote(m[2] or "")
    if slug in (".", "..") or any(c in slug for c in ("/", "\\", "?", "#")):
        return None
    if m[1] == "album":
        return p._replace(query=f"i={track_id}", fragment="").geturl() if query.get("i") == [track_id] else None
    return p._replace(query="", fragment="").geturl() if m[3] == track_id else None


def _rows(raw, maximum):
    if not isinstance(raw, list) or len(raw) > maximum:
        raise _invalid_response()
    tracks = []
    for row in raw:
        if (not isinstance(row, dict) or not isinstance(row.get("id"), str)
                or not apple.TRACK_ID.fullmatch(row["id"]) or type(row.get("duration_ms")) is not int
                or not 0 <= row["duration_ms"] <= 2**31 - 1):
            raise _invalid_response()
        tracks.append({"id": row["id"], "title": _text(row.get("title"), True), "artist": _text(row.get("artist")),
                       "duration_ms": row["duration_ms"], "cover_url": _image(row.get("cover_url")), "url": _track_link(row.get("url"), row["id"])})
    return tracks


def _collection(raw, source, kind):
    if (not isinstance(raw, dict) or raw.get("provider") != "apple" or raw.get("source") != source
            or raw.get("album") is not (kind == "album") or type(raw.get("complete")) is not bool
            or type(raw.get("total")) is not int):
        raise _invalid_response()
    rows = _rows(raw.get("tracks"), apple.MAX_TRACKS)
    if not len(rows) <= raw["total"] <= 2**31 - 1 or (raw["complete"] and len(rows) != raw["total"]):
        raise _invalid_response()
    return {"provider": "apple", "source": source, "album": raw["album"], "title": _text(raw.get("title"), True),
            "owner": _text(raw.get("owner")), "cover_url": _image(raw.get("cover_url")), "total": raw["total"],
            "complete": raw["complete"], "tracks": rows}


@router.post("/import")
async def import_by_link(request: Request, response: Response, s: Session = Depends(_auth)):
    body = await _body(request, {"url"}, _invalid())
    url = body.get("url")
    if (not isinstance(url, str) or len(url) > 2048 or any(ord(c) < 33 or ord(c) == 127 or
            0xD800 <= ord(c) <= 0xDFFF or c == "\\" for c in url)):
        raise _invalid()
    try:
        parts = urlsplit(url)
    except ValueError:
        raise _invalid() from None
    if parts.scheme != "https":
        raise _invalid()
    host = parts.netloc.lower()
    if host in deezer.HOSTS:
        if deezer.parse_external_link(url) is None:
            raise _invalid()
        try:
            if not deezer.approved():
                raise _unavailable(deezer.APPROVAL_REQUIRED)
            with request.app.state.catalog_budget.reserve(s.user_id):
                result = await deezer.import_playlist(url)
        except deezer.DeezerCatalogUnavailable:
            raise _unavailable(deezer.APPROVAL_REQUIRED) from None
        except apple.AppleCatalogError as exc:
            raise _apple_error(exc) from None
        except TimeoutError:
            raise _unavailable("upstream_unavailable") from None
        response.headers.update(NO_STORE)
        return result
    if host in ("vk.com", "www.vk.com", "m.vk.com"):
        try:
            vk.parse_link(url)
        except vk.VKCatalogError:
            raise _invalid() from None
        raise _unavailable(vk.capabilities()["reason"])
    if host != "music.apple.com":
        raise _invalid()
    try:
        # A song shared from an album is not a request for the entire album.
        if "i" in parse_qs(parts.query, keep_blank_values=True, max_num_fields=16):
            raise _invalid()
    except ValueError:
        raise _invalid() from None
    try:
        song = re.fullmatch(r"/([a-z]{2})/song/[^/]+/([0-9]{1,24})/?", parts.path)
        if song:
            store, identifier = song.groups()
            kind, canonical = "song", itunes._url(store, "song", identifier)
        else:
            store, kind, identifier, canonical = apple.parse_collection_link(url)
        token = apple.configured_developer_token()
        with request.app.state.catalog_budget.reserve(s.user_id):
            if kind == "song" or (kind == "album" and not token):
                with request.app.state.itunes_budget.reserve(s.user_id):
                    item = await itunes.lookup(store, "track" if kind == "song" else kind, identifier)
                raw = apple._collection(kind, item["title"], item["artist"], item["cover_url"],
                                        item["tracks"], item["total"], item["complete"])
                raw["source"] = canonical
            elif token:
                raw = await apple.import_collection(canonical, developer_token=token)
            else:
                raise _unavailable("catalog_not_configured")
    except apple.AppleCatalogError as exc:
        raise _apple_error(exc) from None
    response.headers.update(NO_STORE)
    return _collection(raw, canonical, kind)


@router.post("/search")
async def search(request: Request, response: Response, s: Session = Depends(_auth)):
    invalid = ApiError(400, "invalid_query", "Проверь параметры поиска.", NO_STORE)
    body = await _body(request, {"provider", "query", "storefront", "limit"}, invalid)
    provider, query = body.get("provider"), body.get("query")
    storefront, limit = body.get("storefront", "us"), body.get("limit", 25)
    if (not isinstance(query, str) or not query.strip() or len(query) > 200 or
            any(ord(c) < 32 or ord(c) == 127 or 0xD800 <= ord(c) <= 0xDFFF for c in query) or
            not isinstance(storefront, str) or not re.fullmatch(r"[a-zA-Z]{2}", storefront) or
            type(limit) is not int or not 1 <= limit <= 25 or not isinstance(provider, str) or
            provider not in ("apple", "deezer", "vk")):
        raise invalid
    cap = _caps()["providers"][provider]
    if not cap["search"]:
        raise _unavailable(cap["reason"])
    if provider == "deezer":
        try:
            with request.app.state.catalog_budget.reserve(s.user_id):
                rows = await deezer.search(query, limit=limit)
        except deezer.DeezerCatalogUnavailable:
            raise _unavailable(deezer.APPROVAL_REQUIRED) from None
        except apple.AppleCatalogError as exc:
            raise _apple_error(exc) from None
        response.headers.update(NO_STORE)
        return {"provider": "deezer", "tracks": rows}
    token = apple.configured_developer_token()
    if not token:
        raise _unavailable("catalog_not_configured")
    try:
        with request.app.state.catalog_budget.reserve(s.user_id):
            rows = await apple.search(query, developer_token=token, storefront=storefront.lower(), limit=limit)
    except apple.AppleCatalogError as exc:
        raise _apple_error(exc) from None
    response.headers.update(NO_STORE)
    return {"provider": "apple", "tracks": _rows(rows, limit)}


@router.post("/itunes")
async def itunes_discover(request: Request, response: Response, s: Session = Depends(_auth)):
    """Search or open a typed iTunes object. No client-controlled upstream URL."""
    invalid = ApiError(400, "invalid_query", "Проверь параметры поиска.", NO_STORE)
    body = await _body(request, {"query", "id", "kind", "storefront"}, invalid)
    store, kind = body.get("storefront", "us"), body.get("kind", "track")
    query, identifier = body.get("query"), body.get("id")
    if (not isinstance(store, str) or not re.fullmatch(r"[a-zA-Z]{2}", store)
            or not isinstance(kind, str) or kind not in itunes.ENTITIES
            or ("query" in body) == ("id" in body)):
        raise invalid
    store = store.lower()
    try:
        if "query" in body:
            if (not isinstance(query, str) or not query.strip() or len(query) > 200
                    or any(ord(c) < 32 or ord(c) == 127 or 0xD800 <= ord(c) <= 0xDFFF for c in query)):
                raise invalid
            with request.app.state.catalog_budget.reserve(s.user_id), request.app.state.itunes_budget.reserve(s.user_id):
                result = {"items": await itunes.search(query.strip(), store=store, kind=kind, limit=25)}
        else:
            if not isinstance(identifier, str) or not apple.TRACK_ID.fullmatch(identifier):
                raise invalid
            with request.app.state.catalog_budget.reserve(s.user_id), request.app.state.itunes_budget.reserve(s.user_id):
                result = {"item": await itunes.lookup(store, kind, identifier)}
    except apple.AppleCatalogError as exc:
        raise _apple_error(exc) from None
    response.headers.update(NO_STORE)
    return result


@router.post("/deezer")
async def deezer_discover(request: Request, response: Response, s: Session = Depends(_auth)):
    """Search or open a typed Deezer object. No client-controlled upstream URL."""
    invalid = ApiError(400, "invalid_query", "Проверь параметры поиска.", NO_STORE)
    body = await _body(request, {"query", "id", "kind"}, invalid)
    query, identifier, kind = body.get("query"), body.get("id"), body.get("kind", "track")
    if not isinstance(kind, str) or kind not in deezer.KINDS or ("query" in body) == ("id" in body):
        raise invalid
    if "query" in body:
        if (not isinstance(query, str) or not query.strip() or len(query) > 200
                or any(ord(c) < 32 or ord(c) == 127 or 0xD800 <= ord(c) <= 0xDFFF for c in query)):
            raise invalid
    elif not isinstance(identifier, str) or not deezer._id(identifier):
        raise invalid
    if not deezer.approved():
        raise _unavailable(deezer.APPROVAL_REQUIRED)
    try:
        with request.app.state.catalog_budget.reserve(s.user_id):
            if identifier is not None:
                result = {"item": await deezer.lookup(deezer.DeezerExternalLink(kind, identifier))}
            else:
                result = {"items": await deezer.search(query, kind=kind)}
    except deezer.DeezerCatalogUnavailable:
        raise _unavailable(deezer.APPROVAL_REQUIRED) from None
    except apple.AppleCatalogError as exc:
        raise _apple_error(exc) from None
    except TimeoutError:
        raise _unavailable("upstream_unavailable") from None
    response.headers.update(NO_STORE)
    return result
