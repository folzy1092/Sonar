"""Подпись блока `subscription` в `/me`: клиент проверяет её открытым ключом и так убеждается, что подписка пришла от сервера.

Закрытый ключ (Ed25519, 32 байта) создаётся при первом запросе и лежит в `kv` рядом с остальными секретами БД; открытый
отдаёт `GET /api/sub-key`. Подпись — над строкой `message()`: поля подписки, id человека и время выдачи (`iat`, мс).
**Строку менять во всех клиентах сразу** (ПК, iPhone, Android: проверка `subscription.sig`).
"""
from __future__ import annotations

import base64
import sqlite3

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

from .db import kv_get, kv_set, now_ms

KEY = "sub_sign_key"
PREFIX = "sonar-sub1"


def _b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def _unb64(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def _private(con: sqlite3.Connection) -> Ed25519PrivateKey:
    seed = kv_get(con, KEY)
    if seed:
        return Ed25519PrivateKey.from_private_bytes(_unb64(seed))
    key = Ed25519PrivateKey.generate()
    kv_set(con, KEY, _b64(key.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                                            serialization.NoEncryption())))
    return key


def public_key(con: sqlite3.Connection) -> str:
    """Открытый ключ для клиентов (base64url, 32 байта)."""
    return _b64(_private(con).public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw))


def message(uid: str, sub: dict, iat: int) -> bytes:
    """Что подписано: `sonar-sub1|uid|deep|plan|until|via|limits|dev|iat`, deep, limits и dev — 1/0, пустое поле — пустая строка."""
    def part(v) -> str:
        if isinstance(v, bool):
            return "1" if v else "0"
        return "" if v is None else str(v)
    return "|".join([PREFIX, uid, part(sub.get("deep")), part(sub.get("plan")), part(sub.get("until")),
                     part(sub.get("via")), part(sub.get("limits")), part(sub.get("dev")), str(iat)]).encode()


def sign(con: sqlite3.Connection, uid: str, sub: dict, now: int | None = None) -> dict:
    """`sub` + `iat` + `sig`."""
    iat = now if now is not None else now_ms()
    return {**sub, "iat": iat, "sig": _b64(_private(con).sign(message(uid, sub, iat)))}


def verify(public_b64: str, uid: str, sub: dict) -> bool:
    """Как проверяет клиент (для тестов и справки)."""
    try:
        iat, sig = sub["iat"], sub["sig"]
        Ed25519PublicKey.from_public_bytes(_unb64(public_b64)).verify(_unb64(sig), message(uid, sub, int(iat)))
        return True
    except (KeyError, ValueError, TypeError, InvalidSignature):
        return False
