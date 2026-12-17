"""Подключение ключей обновления из настроек процесса."""
from __future__ import annotations

import base64
import binascii
import os
from functools import lru_cache
from pathlib import Path

from cryptography.hazmat.primitives.serialization import load_pem_private_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

from . import update_signing
from .update_signing import SigningError


@lru_cache(maxsize=1)
def artifact_keys() -> dict[str, Ed25519PublicKey]:
    configured = os.environ.get("SONAR_UPDATE_CI_PUBLIC_KEYS", "").strip()
    keys = {}
    for token in configured.split(",") if configured else ():
        try:
            encoded = token.strip()
            raw = base64.urlsafe_b64decode(encoded + "=")
            if base64.urlsafe_b64encode(raw).decode().rstrip("=") != encoded:
                raise ValueError
            key = Ed25519PublicKey.from_public_bytes(raw)
        except (ValueError, binascii.Error):
            raise SigningError("Неверный открытый ключ CI") from None
        keys[update_signing.key_id(key)] = key
    return keys


@lru_cache(maxsize=1)
def decision_key() -> Ed25519PrivateKey | None:
    filename = os.environ.get("SONAR_UPDATE_DECISION_KEY_FILE", "").strip()
    if not filename:
        return None
    try:
        key = load_pem_private_key(Path(filename).read_bytes(), password=None)
    except (OSError, ValueError, TypeError):
        raise SigningError("Неверный ключ решений") from None
    if not isinstance(key, Ed25519PrivateKey) or update_signing.key_id(key.public_key()) in artifact_keys():
        raise SigningError("Для решений требуется отдельный ключ Ed25519")
    return key
