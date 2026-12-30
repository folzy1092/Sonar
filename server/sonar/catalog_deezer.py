"""Deezer: safe external links only, catalog blocked pending provider approval.

The provider's 2026-10-27 developer terms reserve API use to expressly approved
applications, prohibit ordinary commercial use and local copies of Content, and
restrict integrations into on-demand streaming applications. A separate written
agreement is required for Sonar. Do not equate public HTTP reachability with
permission, and do not add a flag that enables unauthorized API access.

This module deliberately has no HTTP client, transport injection, SDK, credentials,
metadata cache, music URLs, short-link expansion or provider fallback. A future
approved integration must be reviewed against the granted scopes first.
"""
from __future__ import annotations

from dataclasses import dataclass
import re
from urllib.parse import urlsplit

HOSTS = frozenset({"deezer.com", "www.deezer.com"})
MAX_LINK_LENGTH = 2048
MAX_ID = (1 << 63) - 1
APPROVAL_REQUIRED = "provider_approval_required"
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


def capabilities() -> dict[str, bool | str]:
    """No metadata permission or account/playback integration is known for Sonar."""
    return {"external_link": True, "search": False, "playlist_import": False,
            "login": False, "playback": False, "reason": APPROVAL_REQUIRED}


def search(query: str, *, limit: int = 20) -> None:
    """Reserved contract; fail closed, do not return misleading empty results."""
    raise DeezerCatalogUnavailable()


def import_playlist(link: str, *, limit: int = 500) -> None:
    """Reserved contract; no copying provider content without written approval."""
    raise DeezerCatalogUnavailable()
