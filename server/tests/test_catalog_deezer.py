import socket

import pytest

from sonar import catalog_deezer as d


@pytest.mark.parametrize(("url", "kind", "identifier"), [
    ("https://www.deezer.com/playlist/12345", "playlist", "12345"),
    ("https://deezer.com/us/album/42?utm_source=example", "album", "42"),
    ("https://www.deezer.com/en-US/track/1/#token", "track", "1"),
    ("https://DEEZER.COM/artist/999999999999999999", "artist", "999999999999999999"),
])
def test_canonical_consumer_link(url, kind, identifier):
    link = d.parse_external_link(url)
    assert link == d.DeezerExternalLink(kind, identifier)
    assert link.url == f"https://www.deezer.com/{kind}/{identifier}"


@pytest.mark.parametrize("url", [
    None, 12, "", "https://deezer.com/playlist/" + "1" * 2050,
    "https://deezer.com.evil.example/playlist/1", "https://evil.example/playlist/1?deezer.com",
    "https://deezer.com@evil.example/playlist/1", "https://evil.example@deezer.com/playlist/1",
    "https://www.deezer.com:443/playlist/1", "https://deezer.com./playlist/1",
    "http://www.deezer.com/playlist/1", "//www.deezer.com/playlist/1",
    "https://api.deezer.com/playlist/1", "https://deezer.page.link/example", "https://link.deezer.com/example",
    "https://deezer.com/playlist/0", "https://deezer.com/playlist/01", "https://deezer.com/playlist/-1",
    "https://deezer.com/playlist/1.0", "https://deezer.com/playlist/１",
    "https://deezer.com/playlist/9223372036854775808", "https://deezer.com/playlist/12345678901234567890",
    "https://deezer.com/playlist/1/track/2", "https://deezer.com/playlist/../playlist/1",
    "https://deezer.com/%70laylist/1", "https://deezer.com/playlist/%31", "https://deezer.com/playlist/1%2F",
    "https://deezer.com\\evil.example/playlist/1", "https://deezer.com\n/playlist/1",
    " https://deezer.com/playlist/1", "https://deezer.com/profile/1", "https://[broken/playlist/1",
])
def test_reject_unsafe_or_unknown_links(url):
    assert d.parse_external_link(url) is None


def test_default_fail_closed_and_no_network(monkeypatch):
    def surprise_network(*args, **kwargs):
        pytest.fail("No network permitted for Deezer link or unavailable catalog")
    monkeypatch.setattr(socket, "getaddrinfo", surprise_network)
    monkeypatch.setattr(socket, "create_connection", surprise_network)
    assert d.capabilities() == {"external_link": True, "search": False, "playlist_import": False,
                               "login": False, "playback": False, "reason": d.APPROVAL_REQUIRED}
    assert d.parse_external_link("https://deezer.com/playlist/100").id == "100"
    for query in ("demo", "https://deezer.com/playlist/100", "https://evil.example/not-a-playlist"):
        with pytest.raises(d.DeezerCatalogUnavailable, match=d.APPROVAL_REQUIRED):
            d.search(query)
        with pytest.raises(d.DeezerCatalogUnavailable, match=d.APPROVAL_REQUIRED):
            d.import_playlist(query)
