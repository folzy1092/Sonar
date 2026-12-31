"""Public iTunes Search API. Only catalog metadata crosses the Sonar boundary."""
from contextlib import asynccontextmanager

import aiohttp

from . import catalog_apple as apple

ORIGIN = "https://itunes.apple.com"
PER_MINUTE = 20  # предел Apple на адрес сервера: https://performance-partners.apple.com/search-api
ENTITIES = {"track": "song", "album": "album", "artist": "musicArtist"}


@asynccontextmanager
async def _client():
    async with aiohttp.ClientSession(trust_env=False, cookie_jar=aiohttp.DummyCookieJar()) as session:
        yield session


async def _results(method, params, session=None):
    if session is None:
        async with _client() as session:
            return await _results(method, params, session)
    try:
        body = await apple._get_json(session, f"{ORIGIN}/{method}", None, params=params, public=True)
    except apple.AppleCatalogError as exc:
        # У открытого API нет ключа: 401/403 здесь значит отказ по частоте, а не проблему авторизации.
        if exc.code == "authorization_failed":
            raise apple.AppleCatalogError("rate_limited") from None
        raise
    if not isinstance(body.get("results"), list):
        raise apple.AppleCatalogError("invalid_metadata")
    return [row for row in body["results"] if isinstance(row, dict)]


def _id(value):
    return str(value) if type(value) is int and 0 < value < 10**24 else ""


def _url(store, kind, identifier):
    return f"{apple.PUBLIC_ORIGIN}/{store}/{kind}/-/{identifier}"


def _track(row, store):
    if row.get("wrapperType") != "track" or row.get("kind") != "song":
        return None
    identifier = _id(row.get("trackId"))
    return apple._track(identifier, row.get("trackName"), row.get("artistName"),
                        row.get("trackTimeMillis"), None, _url(store, "song", identifier))


def _entry(row, store, kind):
    if kind == "track":
        return _track(row, store)
    if kind == "album" and row.get("wrapperType") == "collection":
        identifier, title = _id(row.get("collectionId")), apple._string(row.get("collectionName"))
    elif kind == "artist" and row.get("wrapperType") == "artist":
        identifier, title = _id(row.get("artistId")), apple._string(row.get("artistName"))
    else:
        return None
    if not identifier or not title:
        return None
    return {"id": identifier, "title": title, "artist": apple._string(row.get("artistName")) if kind == "album" else "",
            "cover_url": None, "url": _url(store, kind, identifier)}


async def search(query, *, store, kind, limit, session=None):
    rows = await _results("search", {"term": query, "country": store, "media": "music",
                                     "entity": ENTITIES[kind], "limit": limit}, session)
    return [entry for row in rows if (entry := _entry(row, store, kind)) is not None][:limit]


async def lookup(store, kind, identifier, *, session=None):
    params = {"id": identifier, "country": store}
    if kind != "track":
        params.update(entity="song" if kind == "album" else "album", limit=200)
    rows = await _results("lookup", params, session)
    head = next((entry for row in rows if (entry := _entry(row, store, kind)) and entry["id"] == identifier), None)
    if head is None:
        raise apple.AppleCatalogError("not_found")
    if kind == "track":
        tracks = [head]
    else:
        relation = "collectionId" if kind == "album" else "artistId"
        tracks = [entry for row in rows if _id(row.get(relation)) == identifier
                  and (entry := _entry(row, store, "track" if kind == "album" else "album"))]
    total = len(tracks)
    if kind == "album":
        album = next(row for row in rows if row.get("wrapperType") == "collection" and _id(row.get("collectionId")) == identifier)
        total = max(total, apple._integer(album.get("trackCount")))
    return {**head, "tracks": tracks if kind != "artist" else [], "albums": tracks if kind == "artist" else [],
            "total": total, "complete": total == len(tracks)}
