"""VK Music external-link recognition and authorized user-supplied metadata.

VK's public API schema has audio objects but no audio/catalog method definitions.
Do not infer search, import-by-link, authentication or playback from those objects.
No network requests, tokens, access keys, stream URLs, cookies, or private APIs.
"""
from __future__ import annotations

from dataclasses import dataclass
import re
from urllib.parse import parse_qsl, urlsplit

_HOSTS = frozenset({"vk.com", "m.vk.com", "www.vk.com"})
_PAIR = r"(-?[1-9][0-9]{0,18})_([1-9][0-9]{0,18})"
_PAIR_RE = re.compile(_PAIR + "$", re.ASCII)
_BAD_URL = re.compile(r"""[\s\x00-\x1f\x7f"'<>\x60\\]""")
_MAX_ID = 2**63 - 1
MAX_TRACKS = 2_000
MAX_TITLE = 300
MAX_URL = 400
MAX_DURATION_MS = 24 * 60 * 60 * 1000


class VKCatalogError(ValueError):
    """Stable error code, not raw input or upstream/secret data."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


@dataclass(frozen=True)
class Link:
    kind: str  # track | playlist | album
    owner_id: int
    item_id: int
    url: str


def capabilities() -> dict:
    return {
        "provider": "vk",
        "external_links": True,
        "user_metadata_import": True,
        "catalog_search": False,
        "catalog_import_by_link": False,
        "authorization": False,
        "playback": False,
        "reason": "vk_official_catalog_access_unverified",
    }


def _ids(match) -> tuple[int, int]:
    if match is None:
        raise VKCatalogError("invalid_vk_id")
    owner_id, item_id = map(int, match.groups())
    if not (abs(owner_id) <= _MAX_ID and 1 <= item_id <= _MAX_ID):
        raise VKCatalogError("invalid_vk_id")
    return owner_id, item_id


def _link(kind: str, owner_id: int, item_id: int) -> Link:
    pair = f"{owner_id}_{item_id}"
    path = f"/audio{pair}" if kind == "track" else f"/music/{kind}/{pair}"
    return Link(kind, owner_id, item_id, f"https://vk.com{path}")


def parse_link(raw: str) -> Link:
    """Parse known, unkeyed VK object paths; never fetch or verify visibility."""
    if not isinstance(raw, str) or not raw or len(raw) > MAX_URL or _BAD_URL.search(raw):
        raise VKCatalogError("invalid_vk_url")
    try:
        parts = urlsplit(raw)
        if (parts.scheme != "https" or parts.netloc.lower() not in _HOSTS or parts.username is not None
                or parts.password is not None or parts.port is not None or parts.fragment):
            raise VKCatalogError("invalid_vk_url")
    except ValueError as exc:
        if isinstance(exc, VKCatalogError):
            raise
        raise VKCatalogError("invalid_vk_url") from None
    if parts.query:
        # Legacy page overlay URL, no additional parameters or private access key.
        if not re.fullmatch(r"/(?:music|(?:id|club|public|audios)-?[1-9][0-9]{0,18})?/?", parts.path, re.ASCII):
            raise VKCatalogError("invalid_vk_url")
        try:
            values = parse_qsl(parts.query, strict_parsing=True, max_num_fields=1)
        except ValueError:
            raise VKCatalogError("invalid_vk_url") from None
        if len(values) != 1 or values[0][0] != "z":
            raise VKCatalogError("invalid_vk_url")
        match = re.fullmatch("audio_playlist" + _PAIR, values[0][1], re.ASCII)
        if not match:
            raise VKCatalogError("unsupported_vk_link")
        return _link("playlist", *_ids(match))
    for kind, prefix in (("track", "/audio"), ("track", "/music/track/"),
                         ("playlist", "/music/playlist/"), ("album", "/music/album/")):
        match = re.fullmatch(re.escape(prefix) + _PAIR + r"/?", parts.path, re.ASCII)
        if match:
            return _link(kind, *_ids(match))
    # No share/access keys allowed. Do not strip the key and pretend the list is public.
    raise VKCatalogError("unsupported_vk_link")


def _text(raw, *, required: bool = True) -> str:
    if not isinstance(raw, str):
        raise VKCatalogError("invalid_vk_metadata")
    value = raw.strip()
    if ((required and not value) or len(value) > MAX_TITLE
            or any(ord(char) < 32 or ord(char) == 127 for char in value)):
        raise VKCatalogError("invalid_vk_metadata")
    return value


def _track(raw) -> dict:
    if not isinstance(raw, dict):
        raise VKCatalogError("invalid_vk_metadata")
    # Explicit portable owner_id/item id or canonical pair; never accept arbitrary URL/ref.
    pair = raw.get("id")
    if type(raw.get("owner_id")) is int and type(pair) is int:
        pair = f"{raw['owner_id']}_{pair}"
    if not isinstance(pair, str):
        raise VKCatalogError("invalid_vk_metadata")
    owner_id, item_id = _ids(_PAIR_RE.fullmatch(pair))
    duration = raw.get("duration_ms", 0)
    if type(duration) is not int or not 0 <= duration <= MAX_DURATION_MS:
        raise VKCatalogError("invalid_vk_metadata")
    return {
        "id": f"{owner_id}_{item_id}",
        "title": _text(raw.get("title")),
        "artist": _text(raw.get("artist")),
        "duration_ms": duration,
        "cover_url": None,
        "url": _link("track", owner_id, item_id).url,
    }


def import_metadata(source: str, data: dict) -> dict:
    """Normalize metadata from the user's authorized export, without external fetch.

    Output is the shared provider result shape. It proves formatting, not that VK
    exposed, verified, or allows playback of the represented tracks. No arbitrary
    provider-supplied URLs are retained; URL fields are canonical external links.
    """
    link = parse_link(source)
    if not isinstance(data, dict) or not isinstance(data.get("tracks"), list):
        raise VKCatalogError("invalid_vk_metadata")
    tracks = data["tracks"]
    if len(tracks) > MAX_TRACKS:
        raise VKCatalogError("vk_metadata_limit")
    rows = [_track(row) for row in tracks]
    if link.kind == "track" and (len(rows) != 1 or rows[0]["id"] != f"{link.owner_id}_{link.item_id}"):
        raise VKCatalogError("invalid_vk_metadata")
    total = data.get("total", len(rows))
    complete = data.get("complete", False)
    if (type(total) is not int or not len(rows) <= total <= _MAX_ID
            or type(complete) is not bool or complete and total != len(rows)):
        raise VKCatalogError("invalid_vk_metadata")
    return {
        "provider": "vk",
        "source": link.url,
        "album": link.kind == "album",
        "title": _text(data.get("title")),
        "owner": _text(data.get("owner", ""), required=False),
        "cover_url": None,
        "total": total,
        "complete": complete,
        "tracks": rows,
    }
