"""Одноразовое предложение для двух сессий одного владельца. Звук остаётся на клиентах."""
from __future__ import annotations

import json
import re
import secrets

from .. import sessions
from ..db import now_ms
from .errors import ApiError

ACTIVE = ("offered", "ready", "released")
OFFER_MS = 60_000
STEP_MS = 15_000


def _require(ok):
    if not ok:
        raise ApiError(409, "handoff_conflict", "Передача недоступна")


def _track(card):
    _require(isinstance(card, dict))
    ref = card.get("ref")
    _require(isinstance(ref, str) and re.fullmatch(r"(?:sc|ym|sp|yt|ytm):[A-Za-z0-9_-]{1,160}", ref))
    _require(all(isinstance(card.get(k), str) and len(card[k]) <= 512 for k in ("artist", "title")))
    _require(card["title"].strip() and type(card.get("explicit")) is bool)
    _require(type(card.get("duration_ms")) is int and 0 < card["duration_ms"] <= 86_400_000)
    return {k: card[k] for k in ("ref", "title", "artist", "duration_ms", "explicit")}


def _position(card, body):
    pos = body.get("position_ms")
    _require(type(pos) is int and 0 <= pos < card["duration_ms"])
    return pos


def exchange(con, session, body):
    uid, actor = session.user_id, session.id
    now = now_ms()
    action = body.get("action")
    # Повтор последней команды после потери ответа ещё минуту видит результат.
    con.execute("DELETE FROM playback_handoffs WHERE expires<=?", (now - OFFER_MS,))
    row = con.execute("SELECT * FROM playback_handoffs WHERE user_id=?", (uid,)).fetchone()
    active = row and row["phase"] in ACTIVE and row["expires"] > now
    if action == "offer":
        target = body.get("target")
        _require(not active and isinstance(target, str) and target != session.device_id)
        peer = sessions.device_row(con, uid, target)
        _require(peer and peer["platform"] in sessions.PLATFORMS)
        card = _track(body.get("track"))
        position = _position(card, body)
        key = secrets.token_hex(16)
        phase, expires = "offered", now + OFFER_MS
        con.execute("INSERT OR REPLACE INTO playback_handoffs(user_id,id,sender,receiver,phase,expires,track,position_ms)"
                    " VALUES(?,?,?,?,?,?,?,?)", (uid, key, actor, peer["id"], phase, expires, json.dumps(card), position))
    else:
        if action == "inbox":
            if not active or row["receiver"] != actor or row["phase"] != "offered":
                return {"phase": "none"}
        else:
            _require(row and row["id"] == body.get("id") and actor in (row["sender"], row["receiver"]))
        key, phase, expires = row["id"], row["phase"], row["expires"]
        card, position = json.loads(row["track"]), row["position_ms"]
        if not active and phase in ACTIVE:
            phase = "expired"
        elif action == "ready" and phase in ("offered", "ready"):
            _require(actor == row["receiver"] and body.get("ref") == card["ref"])
            duration = body.get("duration_ms")
            _require(type(duration) is int and abs(duration - card["duration_ms"]) <= 1000)
            if phase == "offered":
                phase, expires = "ready", now + STEP_MS
        elif action == "release" and phase in ("ready", "released"):
            _require(actor == row["sender"] and body.get("ref") == card["ref"])
            if phase == "ready":
                position = _position(card, body)
                phase, expires = "released", now + STEP_MS
        elif action == "playing" and phase in ("released", "playing"):
            _require(actor == row["receiver"])
            phase = "playing"
        elif action == "cancel":
            # Приёмник уже мог открыть звук. До его отказа или конца срока
            # источник не может отозвать выданное разрешение в одностороннем порядке.
            if active and (phase != "released" or actor == row["receiver"]):
                phase = "cancelled"
        else:
            _require(action in ("status", "inbox"))
        if phase != row["phase"]:
            con.execute("UPDATE playback_handoffs SET phase=?,expires=?,position_ms=? WHERE user_id=?",
                        (phase, expires, position, uid))
    return dict(id=key, phase=phase, remaining_ms=max(0, expires-now), track=card, position_ms=position)
