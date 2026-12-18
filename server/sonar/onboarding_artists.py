"""One account-wide, optional artist decision. Only explicit provider login events arm the picker."""
from __future__ import annotations

import json
import re
import sqlite3

from .db import tx

SOURCES = frozenset(("sc", "ym", "sp", "yt"))
# Provider artist refs are not track refs. Do not invent a ref from an artist name.
ARTIST_ID = {
    "sc": re.compile(r"[1-9][0-9]{0,20}"),
    "ym": re.compile(r"[1-9][0-9]{0,20}"),
    "sp": re.compile(r"[A-Za-z0-9]{22}"),
    "yt": re.compile(r"[A-Za-z0-9_-]{1,128}"),
}


class InvalidSelection(ValueError):
    pass


class ServiceChanged(ValueError):
    pass


def _row(con: sqlite3.Connection, uid: str) -> sqlite3.Row | None:
    return con.execute("SELECT status, services_json, artists_json, generations_json FROM onboarding_artists WHERE user_id = ?", (uid,)).fetchone()


def _view(row: sqlite3.Row | None) -> dict:
    if row is None:
        return {"status": "legacy", "pendingService": None, "connectionGeneration": None, "serviceGenerations": {}, "artists": []}
    services = json.loads(row["services_json"])
    generations = json.loads(row["generations_json"])
    return {"status": row["status"], "pendingService": services[0] if services else None,
            "connectionGeneration": generations.get(services[0], 0) if services else None, "serviceGenerations": generations,
            "artists": json.loads(row["artists_json"])}


def state(con: sqlite3.Connection, uid: str) -> dict:
    return _view(_row(con, uid))


def _revision(value: object) -> bool:
    # Matches exactly representable client integers on all three platforms. Booleans are not revisions.
    return type(value) is int and 0 <= value < 2**53


def service_changed(con: sqlite3.Connection, uid: str, source: str, connected: bool, expected: object) -> dict:
    if not isinstance(source, str) or source not in SOURCES or type(connected) is not bool or not _revision(expected):
        raise InvalidSelection
    return _service_update(con, uid, source, connected, expected)


def invalidate_credentials(con: sqlite3.Connection, uid: str, source: str, *, deleted: bool) -> None:
    # A real credentials deletion is authoritative. A clearing PATCH for a never-connected service is not an auth event.
    _service_update(con, uid, source, False, None, deleted=deleted)


def _service_update(con: sqlite3.Connection, uid: str, source: str, connected: bool, expected: int | None, *, deleted: bool = False) -> dict:
    with tx(con):
        row = _row(con, uid)
        if row is None or row["status"] != "pending":
            return _view(row)
        services = json.loads(row["services_json"])
        generations = json.loads(row["generations_json"])
        rev = generations.get(source, 0)
        if expected is not None and rev != expected:
            raise ServiceChanged
        if connected and source not in services:
            services.append(source)
        elif not connected and source in services:
            services.remove(source)
        elif expected is None and not deleted:
            return _view(row)
        # Re-login to a different provider account can have the very same source.
        # Disconnect while the previous login is in flight must also invalidate it.
        generations[source] = rev + 1
        con.execute("UPDATE onboarding_artists SET services_json=?, generations_json=? WHERE user_id=?",
                    (json.dumps(services), json.dumps(generations), uid))
        return state(con, uid)


def _valid_ref(source: object, ref: object) -> bool:
    if not isinstance(ref, str) or not isinstance(source, str) or source not in SOURCES:
        return False
    prefix, sep, suffix = ref.partition(":")
    return bool(sep and prefix == source + "a" and ARTIST_ID[source].fullmatch(suffix))


def _artists(values: object) -> list[dict]:
    if not isinstance(values, list) or len(values) > 2:
        raise InvalidSelection
    ret: list[dict] = []
    for value in values:
        if not isinstance(value, dict) or set(value) - {"ref", "source", "name"}:
            raise InvalidSelection
        ref, name = value.get("ref"), value.get("name")
        source = value.get("source", ref.split(":", 1)[0][:-1] if isinstance(ref, str) else "")
        if not _valid_ref(source, ref) or any(entry["ref"] == ref for entry in ret):
            raise InvalidSelection
        if not isinstance(name, str) or not 1 <= len(name.strip()) <= 200 or any(
            ord(char) < 32 or 0xD800 <= ord(char) <= 0xDFFF for char in name
        ):
            raise InvalidSelection
        ret.append({"ref": ref, "source": source, "name": name.strip()})
    return ret


def decide(con: sqlite3.Connection, uid: str, values: object, generation: object = None) -> dict:
    with tx(con):
        current = state(con, uid)
        if current["status"] != "pending":
            return current  # a retry or the losing device receives the winner, never its stale local draft
        artists = _artists(values)
        if artists and (not _revision(generation) or generation != current["connectionGeneration"]
                        or any(artist["source"] != current["pendingService"] for artist in artists)):
            raise ServiceChanged
        con.execute("UPDATE onboarding_artists SET status=?, services_json='[]', generations_json='{}', artists_json=? WHERE user_id=?",
                    ("selected" if artists else "skipped", json.dumps(artists, ensure_ascii=False), uid))
        return state(con, uid)


def remove(con: sqlite3.Connection, uid: str, source: str, ref: str) -> dict:
    if not _valid_ref(source, ref):
        raise InvalidSelection
    with tx(con):
        current = state(con, uid)
        if current["status"] == "selected":
            kept = [artist for artist in current["artists"] if artist["ref"] != ref]
            if len(kept) != len(current["artists"]):
                con.execute("UPDATE onboarding_artists SET artists_json=? WHERE user_id=?", (json.dumps(kept, ensure_ascii=False), uid))
                current["artists"] = kept
        return current
