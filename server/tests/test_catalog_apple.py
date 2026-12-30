from __future__ import annotations

import asyncio
import json
from types import SimpleNamespace

import pytest

from sonar import catalog_apple as apple

PLAYLIST = "https://music.apple.com/us/playlist/todays-hits/pl.f4d106fed2bd41149aaacabb233eb5eb"
ALBUM = "https://music.apple.com/us/album/housewife/6822497770"
TOKEN = "synthetic.developer.token"


class Response:
    def __init__(self, value, status=200):
        self.status = status
        self.content = SimpleNamespace(iter_chunked=self.iter_chunked)
        self.raw = value if isinstance(value, bytes) else json.dumps(value).encode()

    async def iter_chunked(self, size):
        for start in range(0, len(self.raw), size):
            yield self.raw[start:start+size]

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        return False


class Session:
    def __init__(self, *responses):
        self.responses = iter(responses)
        self.requests = []

    def get(self, url, **kwargs):
        self.requests.append((url, kwargs))
        return next(self.responses)


def _song(tid, **extra):
    return {"type": "songs", "id": tid, "attributes": {"name": "Title", "artistName": "Artist",
            "durationInMillis": 1000, "url": "https://music.apple.com/us/song/test/123", "artwork": {
                "url": "https://is1-ssl.mzstatic.com/image/{w}x{h}bb.jpg"},
            "previews": [{"url": "https://audio-ssl.itunes.apple.com/test.m4a"}],
            "playParams": {"id": "secret"}, **extra}}


@pytest.mark.parametrize("url", [PLAYLIST, ALBUM])
def test_no_token_means_no_public_html_fetch(url):
    session = Session()
    with pytest.raises(apple.AppleCatalogError, match="not_configured"):
        asyncio.run(apple.import_collection(url, developer_token="", session=session))
    assert session.requests == []


@pytest.mark.parametrize("url", ["http://music.apple.com/us/album/x/123", "https://music.apple.com.evil/us/album/x/123",
    "https://music.apple.com@127.0.0.1/us/album/x/123", "https://music.apple.com:443/us/album/x/123",
    "https://music.apple.com/library/playlist/p.abc", "https://music.apple.com/us/artist/x/123",
    "https://music.apple.com/us/album/../123", "https://music.apple.com/us/album/%2F/123",
    "https://music.apple.com/us/album/%00/123", "https://music.apple.com/us/album/x/notnumeric",
    "https://music.apple.com/usa/album/x/123", "https://music.apple.com/us/playlist/x/p.private",
    "https://music.apple.com/us/album/x/123?i=456"])
def test_private_or_non_apple_links_never_request(url):
    session = Session()
    with pytest.raises(apple.AppleCatalogError):
        asyncio.run(apple.import_collection(url, developer_token="", session=session))
    assert session.requests == []


def test_official_search_projects_metadata_and_excludes_audio():
    session = Session(Response({"results": {"songs": {"data": [_song("123"), _song("456", artwork={"url": "https://evil.test/image.jpg"},
        url="https://evil.test/audio.m4a")]}}}))
    tracks = asyncio.run(apple.search("A & B", developer_token=TOKEN, storefront="RU", session=session))
    assert len(tracks) == 2 and tracks[0]["id"] == "123"
    assert tracks[0]["cover_url"].endswith("600x600bb.jpg")
    assert tracks[1]["cover_url"] is tracks[1]["url"] is None
    assert set(tracks[0]) == {"id", "title", "artist", "duration_ms", "cover_url", "url"}
    url, kwargs = session.requests[0]
    assert url == "https://api.music.apple.com/v1/catalog/ru/search" and kwargs["params"]["term"] == "A & B"
    assert kwargs["headers"]["Authorization"] == f"Bearer {TOKEN}" and kwargs["allow_redirects"] is False
    assert "m4a" not in str(tracks) and "secret" not in str(tracks)


def test_configured_capabilities_and_missing_token(monkeypatch):
    monkeypatch.delenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", raising=False)
    monkeypatch.delenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", raising=False)
    assert apple.capabilities()["catalog"] is False and apple.capabilities()["import"] is False
    with pytest.raises(apple.AppleCatalogError, match="not_configured"):
        asyncio.run(apple.search("hi", session=Session()))
    monkeypatch.setenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", TOKEN)
    assert apple.capabilities()["catalog"] is False and apple.capabilities()["import"] is False
    monkeypatch.setenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", "true")
    assert apple.capabilities()["catalog"] is True and apple.capabilities()["import"] is True and apple.capabilities()["playback"] is False


def test_official_collection_pagination_and_duplicate_position_preserved():
    path = "/v1/catalog/us/albums/6822497770/tracks"
    session = Session(Response({"data": [{"type": "albums", "id": "6822497770", "attributes": {"name": "Album", "trackCount": 3},
       "relationships": {"tracks": {"data": [_song("123")], "next": path + "?offset=1"}}}]}),
       Response({"data": [_song("456"), _song("123")]}))
    result = asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))
    assert result["source"] == ALBUM and result["album"] is True and result["complete"] is True
    assert [t["id"] for t in result["tracks"]] == ["123", "456", "123"]
    assert all(url.startswith(apple.API_ORIGIN + "/") for url, _ in session.requests)


@pytest.mark.parametrize("next_url", ["https://evil.test/v1/catalog/us/albums/6822497770/tracks?offset=1", "//evil.test/x",
     "/v1/me/library/songs?offset=1", "/v1/catalog/us/albums/6822497770/tracks#fragment"])
def test_official_pagination_never_forwards_token_elsewhere(next_url):
    session = Session(Response({"data": [{"type": "albums", "id": "6822497770", "attributes": {"name": "Album"},
       "relationships": {"tracks": {"data": [_song("123")], "next": next_url}}}]}))
    with pytest.raises(apple.AppleCatalogError, match="invalid_metadata"):
        asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))
    assert len(session.requests) == 1


@pytest.mark.parametrize("status,code", [(401,"authorization_failed"),(403,"authorization_failed"),(404,"not_found"),(429,"rate_limited"),(302,"upstream_error")])
def test_official_auth_and_http_failure_no_fallback(status, code):
    session = Session(Response(b"do not expose token", status))
    with pytest.raises(apple.AppleCatalogError, match=code):
        asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))
    assert len(session.requests) == 1 and session.requests[0][1]["allow_redirects"] is False


def test_body_limit_even_without_content_length(monkeypatch):
    monkeypatch.setattr(apple, "MAX_BODY", 2)
    session = Session(Response(b"big enough"))
    with pytest.raises(apple.AppleCatalogError, match="response_too_large"):
        asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))


def test_official_track_cap_reports_incomplete(monkeypatch):
    monkeypatch.setattr(apple, "MAX_TRACKS", 1)
    session = Session(Response({"data": [{"type": "albums", "id": "6822497770", "attributes": {"name": "Album", "trackCount": 2},
       "relationships": {"tracks": {"data": [_song("123"), _song("456")]}}}]}))
    result = asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))
    assert result["total"] == 2 and len(result["tracks"]) == 1 and not result["complete"]


def test_missing_official_relationship_data_is_not_a_complete_empty_collection():
    session = Session(Response({"data": [{"type": "albums", "id": "6822497770", "attributes": {"name": "Album"}}]}), Response({}))
    with pytest.raises(apple.AppleCatalogError, match="invalid_metadata"):
        asyncio.run(apple.import_collection(ALBUM, developer_token=TOKEN, session=session))
