"""Actual API + authorized synthetic data, without upstream accounts or network."""
from contextlib import contextmanager
import asyncio
import json

import pytest
from fastapi.testclient import TestClient

from sonar import catalog_apple as apple, sessions
from sonar.api import catalog
from sonar.config import Settings
from sonar.web import create_app

ALBUM = "https://music.apple.com/us/album/demo/100"
VK = "https://vk.com/music/playlist/-1_23"
DEEZER = "https://www.deezer.com/playlist/23"
ENDPOINT = "/api/catalog/import"


@pytest.fixture
def client(con, tmp_path, monkeypatch):
    # Never use an operator's credentials in a test.
    monkeypatch.delenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", raising=False)
    monkeypatch.delenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", raising=False)
    monkeypatch.delenv("SONAR_DEEZER_CATALOG_APPROVED", raising=False)
    return TestClient(create_app(con, Settings(data_dir=tmp_path)))


@pytest.fixture
def auth(client, con):
    user = asyncio.run(client.app.state.accounts.register("catalogtest", "synthetic-password"))
    token = sessions.create(con, user.id, sessions.DeviceInfo("catalog-test", "Test", "ios"))
    return {"Authorization": f"Bearer {token}"}


@pytest.fixture
def configured(client, monkeypatch):
    # Both provider authorization and developer credential must have been configured.
    monkeypatch.setenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", "true")
    monkeypatch.setenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", "test.CATALOG.only")
    return client


def post(client, auth, url):
    return client.post(ENDPOINT, json={"url": url}, headers=auth)


def code(r):
    return r.json()["error"]["code"]


@pytest.mark.parametrize("method,path", [("get", "/api/catalog/capabilities"), ("post", ENDPOINT),
                                        ("post", "/api/catalog/search")])
def test_session_required_before_processing(client, method, path):
    r = getattr(client, method)(path)
    assert r.status_code == 401 and code(r) == "auth_required"


def test_caps_are_truthful_and_not_account_credentials(client, auth, monkeypatch):
    def get():
        r = client.get("/api/catalog/capabilities", headers=auth)
        assert r.status_code == 200 and r.headers["cache-control"] == "no-store"
        return r.json()["providers"]
    caps = get()
    assert set(caps) == {"apple", "vk", "deezer"}
    assert {k for k, v in caps.items() if v["playlist_import"]} == set()
    assert all(not c["search"] and not c["playback"] and not c["login"] for c in caps.values())
    monkeypatch.setenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", "test.CATALOG.only")
    monkeypatch.setenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", "true")
    caps = get()
    assert caps["apple"]["playlist_import"] and caps["apple"]["search"] and not caps["apple"]["playback"] and "test.CATALOG.only" not in repr(caps)


@pytest.mark.parametrize("url,reason", [(DEEZER, "provider_approval_required"), (VK, "vk_official_catalog_access_unverified")])
def test_unavailable_catalog_does_not_fetch(client, auth, url, reason, monkeypatch):
    monkeypatch.setattr(apple, "import_collection", lambda *a, **k: pytest.fail("unexpected fetch"))
    r = post(client, auth, url)
    assert r.status_code == 503 and code(r) == "catalog_unavailable" and r.json()["error"]["reason"] == reason


@pytest.mark.parametrize("url", ["http://music.apple.com/us/album/demo/100", "https://example.test/other", "not a link", ALBUM + "?i=101",
                                 "https://www.deezer.com/other", "https://vk.com/settings", None, ["a"]])
def test_bad_inputs_have_no_outbound_fetch(client, auth, url, monkeypatch):
    monkeypatch.setattr(apple, "import_collection", lambda *a, **k: pytest.fail("unexpected fetch"))
    r = post(client, auth, url)
    assert r.status_code == 400 and code(r) == "invalid_link"


def test_extra_fields_and_overlarge_body(client, auth):
    r = client.post(ENDPOINT, json={"url": ALBUM, "developer_token": "must-not-forward"}, headers=auth)
    assert r.status_code == 400 and code(r) == "invalid_link" and "must-not-forward" not in r.text
    r = post(client, auth, "abc" * 8000)
    assert r.status_code == 413


def test_import_entire_real_route_with_synthetic_apple_metadata(client, auth, configured, monkeypatch):
    row = {"type": "songs", "id": "45", "attributes": {"name": "Test track", "artistName": "Test artist",
                                                      "durationInMillis": 2345}}
    data = {"data": [{"type": "albums", "id": "100", "attributes": {"name": "Synthetic", "trackCount": 3},
                       "relationships": {"tracks": {"data": [row, row]}}}]}
    calls = []

    async def transport(_session, url, **kwargs):
        calls.append((url, kwargs))
        return json.dumps(data).encode()
    monkeypatch.setattr(apple, "_body", transport)
    r = post(client, auth, ALBUM + "?campaign=synthetic")
    assert r.status_code == 200 and r.headers["cache-control"] == "no-store"
    assert calls == [("https://api.music.apple.com/v1/catalog/us/albums/100", {"token": "test.CATALOG.only", "params": None})] and "campaign" not in r.text
    assert r.json() == {"provider": "apple", "source": ALBUM, "album": True, "title": "Synthetic", "owner": "",
                        "cover_url": None, "total": 3, "complete": False, "tracks": [
                            {"id": "45", "title": "Test track", "artist": "Test artist",
                             "duration_ms": 2345, "cover_url": None, "url": None}] * 2}


@pytest.mark.parametrize("err,status,expected", [("invalid_metadata", 502, "invalid_response"),
    ("response_too_large", 502, "invalid_response"), ("not_found", 503, "catalog_unavailable"),
    ("authorization_failed", 503, "catalog_unavailable"), ("unavailable", 503, "catalog_unavailable")])
def test_provider_errors_are_stable(client, auth, configured, monkeypatch, err, status, expected):
    async def fails(*args, **kwargs):
        raise apple.AppleCatalogError(err)
    monkeypatch.setattr(apple, "import_collection", fails)
    r = post(client, auth, ALBUM)
    assert r.status_code == status and code(r) == expected


def test_invalid_collection_never_asserts_success(client, auth, configured, monkeypatch):
    async def broken(url, **kwargs):
        return {"source": url, "album": True, "provider": "apple", "total": 99, "tracks": [], "complete": True,
                "title": "Test", "owner": "", "private_extra": "not for client"}
    monkeypatch.setattr(apple, "import_collection", broken)
    r = post(client, auth, ALBUM)
    assert r.status_code == 502 and code(r) == "invalid_response" and "not for client" not in r.text


def test_search_off_and_on(client, auth, monkeypatch):
    body = {"provider": "apple", "query": "Synthetic", "storefront": "DE", "limit": 1}
    def call():
        return client.post("/api/catalog/search", json=body, headers=auth)
    r = call()
    assert r.status_code == 503 and code(r) == "catalog_unavailable"
    monkeypatch.setenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", "fake.search.only")
    monkeypatch.setenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", "true")
    async def fixture(q, *, storefront, limit, developer_token):
        assert (q, storefront, limit) == ("Synthetic", "de", 1)
        return [{"id": "9", "title": "Test", "artist": "", "duration_ms": 0,
                 "url": "https://music.apple.com/de/album/something/100?i=9&foo=never-send",
                 "cover_url": "https://images.mzstatic.com/example.png?key=never-send",
                 "audio": "never-send", "account": "never-send"}]
    monkeypatch.setattr(apple, "search", fixture)
    r = call()
    assert r.status_code == 200 and "never-send" not in r.text
    assert r.json()["tracks"][0]["url"] == "https://music.apple.com/de/album/something/100?i=9"
    for service in ("deezer", "vk"):
        body["provider"] = service
        assert code(call()) == "catalog_unavailable"
    body["limit"] = True
    assert code(call()) == "invalid_query"


def test_budget_429_and_delivery(client, auth, configured, monkeypatch):
    client.app.state.catalog_budget = catalog.CatalogBudget(account=1)
    async def fails(*a, **k):
        raise apple.AppleCatalogError("unavailable")
    monkeypatch.setattr(apple, "import_collection", fails)
    assert post(client, auth, ALBUM).status_code == 503
    r = post(client, auth, ALBUM)
    assert r.status_code == 429 and code(r) == "too_many" and int(r.headers["retry-after"]) > 0


def test_budget_concurrent_accounts_global_and_pruning():
    clock = [0]
    budget = catalog.CatalogBudget(account=2, global_limit=3, simultaneous=2, window=60, clock=lambda: clock[0])
    @contextmanager
    def blocked(user):
        with pytest.raises(catalog.ApiError) as err:
            with budget.reserve(user):
                pytest.fail("unexpected reservation")
        assert err.value.status == 429
        yield
    with budget.reserve("a"):
        with blocked("a"), budget.reserve("b"), blocked("c"):
            pass
    with budget.reserve("c"):
        pass
    with blocked("d"):
        pass
    clock[0] = 60
    with budget.reserve("d"):
        assert budget.by_user == {"d": 1}
    assert not budget.active


def test_missing_provider_setup_has_no_network_and_no_fallback(client, auth, monkeypatch):
    monkeypatch.setattr(apple, "import_collection", lambda *a, **k: pytest.fail("unconfigured catalog fetched"))
    r = post(client, auth, "https://music.apple.com/us/playlist/demo/pl.synthetic")
    assert r.status_code == 503 and code(r) == "catalog_unavailable"
    assert r.json()["error"]["reason"] == "catalog_not_configured"


def test_developer_token_without_approved_access_remains_closed(client, auth, monkeypatch):
    monkeypatch.delenv("SONAR_APPLE_MUSIC_CATALOG_ENABLED", raising=False)
    monkeypatch.setenv("SONAR_APPLE_MUSIC_DEVELOPER_TOKEN", "test.CATALOG.only")
    caps = client.get("/api/catalog/capabilities", headers=auth).json()["providers"]["apple"]
    assert not caps["search"] and not caps["playlist_import"]
    monkeypatch.setattr(apple, "import_collection", lambda *a, **k: pytest.fail("unapproved access"))
    assert code(post(client, auth, "https://music.apple.com/us/playlist/demo/pl.synthetic")) == "catalog_unavailable"

def test_unknown_total_never_forces_a_complete_import(client, auth, configured, monkeypatch):
    async def part(url, **kwargs):
        return {"source": url, "album": True, "provider": "apple", "total": 1, "complete": False,
                "tracks": [{"id": "1", "title": "Synthetic", "artist": "", "duration_ms": 1}],
                "title": "Test", "owner": ""}
    monkeypatch.setattr(apple, "import_collection", part)
    r = post(client, auth, ALBUM)
    assert r.status_code == 200 and r.json()["total"] == len(r.json()["tracks"]) and not r.json()["complete"]


@pytest.mark.parametrize("results", [{"songs": []}, {"songs": {}}, {"songs": None}, {"songs": {"data": {}}},
                                     {"songs": {"data": [{"type": "songs", "attributes": {"name": "Synthetic"}}]}}])
def test_malformed_provider_search_is_not_reported_as_empty_success(client, auth, configured, monkeypatch, results):
    async def transport(_session, _url, **kwargs):
        return json.dumps({"results": results}).encode()
    monkeypatch.setattr(apple, "_body", transport)
    r = client.post("/api/catalog/search", json={"provider": "apple", "query": "Synthetic"}, headers=auth)
    assert r.status_code == 502 and code(r) == "invalid_response"
    assert r.headers["cache-control"] == "no-store"


@pytest.mark.parametrize("results", [{}, {"songs": {"data": []}}])
def test_valid_empty_provider_search_remains_success(client, auth, configured, monkeypatch, results):
    async def transport(_session, _url, **kwargs):
        return json.dumps({"results": results}).encode()
    monkeypatch.setattr(apple, "_body", transport)
    r = client.post("/api/catalog/search", json={"provider": "apple", "query": "Synthetic"}, headers=auth)
    assert r.status_code == 200 and r.json() == {"provider": "apple", "tracks": []}


def test_catalog_is_app_session_only_and_rejects_banned_accounts(client, auth, con, configured, monkeypatch):
    from sonar import web_sessions
    account = client.app.state.accounts.by_login("catalogtest")
    key = client.app.state.accounts.new_token(account)
    web_token = web_sessions.create(con, account.id, "Synthetic browser")
    monkeypatch.setattr(apple, "import_collection", lambda *a, **k: pytest.fail("unauthorized catalog fetch"))
    for headers in ({"Authorization": "Bearer " + key},
                    {"Authorization": "Bearer " + web_token},
                    {"Cookie": web_sessions.COOKIE + "=" + web_token}):
        r = post(client, headers, ALBUM)
        assert r.status_code == 401 and code(r) == "auth_required"
        assert r.headers["cache-control"] == "no-store"
    con.execute("UPDATE users SET banned=1, ban_reason='synthetic restriction' WHERE id = ?", (account.id,))
    r = post(client, auth, ALBUM)
    assert r.status_code == 403 and code(r) == "account_banned"


def test_catalog_access_log_does_not_contain_provider_credentials_or_link(client, auth, configured, monkeypatch, caplog):
    import logging

    async def unavailable(*a, **k):
        raise apple.AppleCatalogError("authorization_failed")
    monkeypatch.setattr(apple, "import_collection", unavailable)
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        r = post(client, auth, ALBUM + "?campaign=synthetic-private-marker")
    assert r.status_code == 503 and code(r) == "catalog_unavailable"
    lines = [record.getMessage() for record in caplog.records if record.name == "sonar.web"]
    assert any("/api/catalog/import -> 503" in line for line in lines)
    assert all(value not in repr(lines) and value not in r.text
               for value in (ALBUM, "synthetic-private-marker", "test.CATALOG.only", auth["Authorization"]))


def test_itunes_is_metadata_only_and_album_lookup_preserves_total(client, auth, monkeypatch):
    fixtures = {
        "track": {"wrapperType": "track", "kind": "song", "trackId": 101, "collectionId": 100,
                  "artistId": 99, "trackName": "Test song", "artistName": "Test artist", "trackTimeMillis": 12345,
                  "previewUrl": "https://example.invalid/preview"},
        "album": {"wrapperType": "collection", "collectionId": 100, "artistId": 99,
                  "artistName": "Test artist", "collectionName": "Test album", "trackCount": 2},
        "artist": {"wrapperType": "artist", "artistId": 99, "artistName": "Test artist"},
    }
    calls = []

    async def transport(_session, url, **kwargs):
        calls.append((url, kwargs))
        assert kwargs["public"] is True and "token" not in kwargs
        return json.dumps({"results": list(fixtures.values())}).encode()

    monkeypatch.setattr(apple, "_body", transport)
    endpoint = "/api/catalog/itunes"
    for kind in fixtures:
        search = client.post(endpoint, json={"kind": kind, "query": "Test"}, headers=auth)
        assert search.status_code == 200 and len(search.json()["items"]) == 1
        assert "preview" not in search.text
    artist = client.post(endpoint, json={"kind": "artist", "id": "99"}, headers=auth)
    assert artist.json()["item"]["albums"][0]["id"] == "100"
    album = post(client, auth, ALBUM)
    assert album.status_code == 200 and album.json()["total"] == 2 and not album.json()["complete"]
    song = post(client, auth, "https://music.apple.com/us/song/-/101")
    assert song.status_code == 200 and [row["id"] for row in song.json()["tracks"]] == ["101"]
    assert all(url.startswith("https://itunes.apple.com/") for url, _ in calls)
    assert all("preview" not in response.text for response in (album, song, artist))
    assert client.post(endpoint, json={"kind": "artist", "id": "../100"}, headers=auth).status_code == 400
    assert len(calls) == 6


def test_itunes_throttling_is_not_reported_as_authorization(client, auth, monkeypatch):
    calls = []

    async def refused(*_args, **_kwargs):
        calls.append(1)
        raise apple.AppleCatalogError("authorization_failed")

    monkeypatch.setattr(apple, "_body", refused)
    client.app.state.itunes_budget = catalog.CatalogBudget(global_limit=2)
    search = {"kind": "track", "query": "Test"}
    for r in (client.post("/api/catalog/itunes", json=search, headers=auth), post(client, auth, ALBUM)):
        assert r.status_code == 503 and r.json()["error"]["reason"] == "provider_rate_limit"
    r = client.post("/api/catalog/itunes", json=search, headers=auth)
    assert r.status_code == 429 and code(r) == "too_many" and r.headers["retry-after"] == "60"
    assert len(calls) == 2


def test_deezer_discovery_and_import_share_catalog_access_gate(client, auth, monkeypatch):
    url = "https://www.deezer.com/playlist/23"
    payload = {"query": "Synthetic", "kind": "track"}
    route = "/api/catalog/deezer"
    assert code(client.post(route, json=payload, headers=auth)) == "catalog_unavailable"
    monkeypatch.setenv("SONAR_DEEZER_CATALOG_APPROVED", "1")

    async def fetch(_session, uri, _token, *, params, public):
        assert public and uri.startswith("https://api.deezer.com/")
        if uri.endswith("/playlist/23"):
            return {"id": 23, "title": "List", "public": True, "nb_tracks": 1}
        return {"data": [{"id": 111, "title": "Synthetic", "artist": {"name": "One"}, "duration": 30,
                          "preview": "https://example.invalid/music"}], "total": 1}

    monkeypatch.setattr(apple, "_get_json", fetch)
    found = client.post(route, json=payload, headers=auth)
    assert found.status_code == 200 and found.json()["items"][0]["id"] == "111"
    result = post(client, auth, url)
    assert result.status_code == 200 and result.json()["provider"] == "deezer"
    assert result.json()["tracks"][0]["title"] == "Synthetic" and "preview" not in result.text
