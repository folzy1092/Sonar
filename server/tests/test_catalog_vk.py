"""Offline and synthetic VK metadata/link tests: no network or access credentials."""
import pytest

from sonar import catalog_vk as vk


@pytest.mark.parametrize("source,kind,owner,item,canonical", [
    ("https://vk.com/music/playlist/-12_345", "playlist", -12, 345, "https://vk.com/music/playlist/-12_345"),
    ("https://www.vk.com/music/album/-1_2/", "album", -1, 2, "https://vk.com/music/album/-1_2"),
    ("https://m.vk.com/audio42_17", "track", 42, 17, "https://vk.com/audio42_17"),
    ("https://vk.com/music/track/-1_2", "track", -1, 2, "https://vk.com/audio-1_2"),
    ("https://vk.com/music?z=audio_playlist-12_345", "playlist", -12, 345, "https://vk.com/music/playlist/-12_345"),
    ("https://vk.com/id12?z=audio_playlist%2D12%5F345", "playlist", -12, 345, "https://vk.com/music/playlist/-12_345"),
])
def test_known_public_unkeyed_links(source, kind, owner, item, canonical):
    assert vk.parse_link(source) == vk.Link(kind, owner, item, canonical)


@pytest.mark.parametrize("source", [
    None, "", "https://vk.com", "http://vk.com/audio1_2", "https://evil.local/audio1_2",
    "https://vk.com.evil.local/music/playlist/1_2", "https://vk.com@evil.local/music/playlist/1_2",
    "https://x@vk.com/audio1_2", "https://x:y@vk.com/audio1_2", "https://vk.com:443/audio1_2",
    "https://vk.com:/audio1_2", "https://vk.com/audio1_2#secret", "https://vk.com/audio1_2?access_key=secret",
    "https://vk.com/music/playlist/1_2_secret", "https://vk.com/music?z=audio_playlist1_2_secret",
    "https://vk.com/music?z=audio_playlist1_2&z=audio_playlist3_4", "https://vk.com/music?z=audio_playlist1_2&token=secret",
    "https://vk.com/music?z=audio_playlist1_2%00", "https://vk.com/music/playlist/0_2",
    "https://vk.com/music/playlist/-0_2", "https://vk.com/music/playlist/01_2", "https://vk.com/music/playlist/1_0",
    "https://vk.com/music/playlist/1_9223372036854775808", "https://vk.com/music/playlist/-9223372036854775808_2",
    "https://vk.com/music/playlist/1_٢", "https://vk.com/music/../audio1_2", "https://vk.com/music%2fplaylist/1_2",
    "https://vk.com/music/playlist/1_2\n", "https://vk.com\\@evil.local/audio1_2",
    "https://vk.com/audio1_2?" + "x" * 410,
])
def test_invalid_or_private_links_fail_closed(source):
    with pytest.raises(vk.VKCatalogError) as err:
        vk.parse_link(source)
    assert "secret" not in str(err.value)


def test_user_metadata_preserves_order_duplicates_and_strips_external_fields():
    source = "https://m.vk.com/music/playlist/-2_9"
    row = {"id": 71, "owner_id": -2, "title": " Synthetic Track ", "artist": "Fixture", "duration_ms": 1500,
           "url": "https://evil.local/hidden.mp3", "access_key": "secret", "cover_url": "https://evil.local/pic"}
    result = vk.import_metadata(source, {"title": "Synthetic playlist", "owner": "Fixture owner", "total": 2,
                                        "complete": True, "tracks": [row, row], "access_token": "secret"})
    assert result == {
        "provider": "vk", "source": "https://vk.com/music/playlist/-2_9", "album": False,
        "title": "Synthetic playlist", "owner": "Fixture owner", "cover_url": None, "total": 2, "complete": True,
        "tracks": [{"id": "-2_71", "title": "Synthetic Track", "artist": "Fixture", "duration_ms": 1500,
                    "cover_url": None, "url": "https://vk.com/audio-2_71"}] * 2,
    }
    assert "secret" not in str(result) and ".mp3" not in str(result)


def test_album_and_incomplete_user_export():
    result = vk.import_metadata("https://vk.com/music/album/12_3", {
        "title": "Synthetic album", "total": 100, "tracks": [{"id": "12_7", "title": "Song", "artist": "Test"}]})
    assert result["album"] is True and result["total"] == 100 and not result["complete"]
    assert result["tracks"][0]["duration_ms"] == 0


@pytest.mark.parametrize("bad", [
    {}, {"title": "x", "tracks": None}, {"title": "", "tracks": []},
    {"title": "x", "tracks": [None]}, {"title": "x", "tracks": [{"id": True, "title": "x", "artist": "y"}]},
    {"title": "x", "tracks": [{"id": "1_2_key", "title": "x", "artist": "y"}]},
    {"title": "x", "tracks": [{"id": "1_2", "title": "\x00x", "artist": "y"}]},
    {"title": "x", "tracks": [{"id": "1_2", "title": "x", "artist": "y", "duration_ms": True}]},
    {"title": "x", "tracks": [{"id": "1_2", "title": "x", "artist": "y", "duration_ms": -1}]},
    {"title": "x", "tracks": [], "total": True}, {"title": "x", "tracks": [], "total": -1},
    {"title": "x", "tracks": [], "total": 1, "complete": True},
    {"title": "x", "tracks": [], "complete": "true"}, {"title": "x", "tracks": [None] * (vk.MAX_TRACKS + 1)},
])
def test_malformed_metadata_rejected(bad):
    with pytest.raises(vk.VKCatalogError):
        vk.import_metadata("https://vk.com/music/playlist/1_2", bad)


def test_single_track_requires_matching_id():
    data = {"title": "T", "tracks": [{"id": "1_2", "title": "T", "artist": "A"}]}
    assert vk.import_metadata("https://vk.com/audio1_2", data)["source"] == "https://vk.com/audio1_2"
    with pytest.raises(vk.VKCatalogError):
        vk.import_metadata("https://vk.com/audio2_3", data)


def test_capability_is_not_authenticated_catalog():
    caps = vk.capabilities()
    assert caps["external_links"] and caps["user_metadata_import"]
    assert all(not caps[key] for key in ("catalog_search", "catalog_import_by_link", "authorization", "playback"))
    assert caps["reason"] == "vk_official_catalog_access_unverified"
