"""Подписи метаданных сборки и решения о выпуске в формате Compact JWS (RFC 7515).

Для сборки и решения используются разные ключи Ed25519 (RFC 8037).
Верификатор получает два набора доверенных открытых ключей извне.
"""
from __future__ import annotations

import base64
import binascii
import hashlib
import json
import re
from collections.abc import Mapping
from urllib.parse import SplitResult, urlsplit

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

ARTIFACT_TYPE = "sonar-artifact+jws"
DECISION_TYPE = "sonar-decision+jws"
FLAGS_TYPE = "sonar-flags+jws"
MAX_JWS_LENGTH = 8192
MAX_JSON_INTEGER = (1 << 53) - 1
ARTIFACT_FIELDS = {"platform", "id", "published_at", "size", "sha256"}
DECISION_FIELDS = {"platform", "artifact_id", "sha256", "channel", "audience", "mode", "mandatory",
                   "revision", "expires_at", "url"}
FLAGS_FIELDS = {"revision", "issued_at", "expires_at", "flags"}
FLAG_VALUE_FIELDS = {"platforms", "until"}
FLAGS_MAX = 32
FLAG_PLATFORMS = ("android", "ios", "windows")   # по алфавиту: так же отсортирован platforms в подписанных данных
FLAG_NAME_RE = re.compile(r"[a-z][a-z0-9_]{0,31}")
FILES = {"windows": "Sonar-setup.exe", "ios": "Sonar.ipa", "android": "Sonar.apk", "macos": "Sonar.app.tar.gz"}
CHANNELS = ("release", "beta", "dev")
TAG_RE = re.compile(r"(?:(?:windows|macos)-v[0-9]+\.[0-9]+\.[0-9]+[0-9A-Za-z.+-]{0,32}|(?:ios|android)-build-[0-9]{1,9})")
SHA_RE = re.compile(r"[0-9a-f]{64}")
AUDIENCE_RE = re.compile(r"[A-Za-z0-9._:-]{1,128}")
B64_RE = re.compile(r"[A-Za-z0-9_-]+")
HOST_RE = re.compile(r"[A-Za-z0-9.\-:\[\]]+")


class SigningError(ValueError):
    """Некорректный манифест. Сообщение не включает содержимое или URL."""


class UntrustedKeyError(SigningError):
    """Подпись сделана ключом, которого нет среди доверенных (например, после ротации ключа CI)."""


def _b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _unb64(segment: str) -> bytes:
    if not B64_RE.fullmatch(segment):
        raise SigningError("Неверная кодировка JWS")
    try:
        raw = base64.b64decode(segment + "=" * (-len(segment) % 4), altchars=b"-_", validate=True)
    except binascii.Error:
        raise SigningError("Неверная кодировка JWS") from None
    if _b64(raw) != segment:
        raise SigningError("Неверная кодировка JWS")
    return raw


def key_id(key: Ed25519PublicKey) -> str:
    return _b64(hashlib.sha256(key.public_bytes_raw()).digest())


def _unique_object(pairs: list[tuple[str, object]]) -> dict:
    obj = {}
    for name, value in pairs:
        if name in obj:
            raise SigningError("Повторяющееся поле JWS")
        obj[name] = value
    return obj


def _json_object(raw: bytes) -> dict:
    try:
        obj = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique_object)
    except (ValueError, RecursionError):
        raise SigningError("Неверный объект JSON в JWS") from None
    if type(obj) is not dict:
        raise SigningError("Ожидался объект JSON в JWS")
    return obj


def _encode(obj: dict) -> str:
    return _b64(json.dumps(obj, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii"))


def _sign(payload: dict, key: Ed25519PrivateKey, purpose: str) -> str:
    protected = _encode({"alg": "EdDSA", "kid": key_id(key.public_key()), "typ": purpose})
    message = f"{protected}.{_encode(payload)}"
    return f"{message}.{_b64(key.sign(message.encode('ascii')))}"


def _verify(token: str, keys: Mapping[str, Ed25519PublicKey], purpose: str) -> dict:
    if type(token) is not str or len(token) > MAX_JWS_LENGTH or token.count(".") != 2:
        raise SigningError("Неверный формат JWS")
    protected, payload, signature = token.split(".")
    header = _json_object(_unb64(protected))
    if header.keys() != {"alg", "kid", "typ"} or header["alg"] != "EdDSA" or header["typ"] != purpose:
        raise SigningError("Неверный заголовок JWS")
    kid = header["kid"]
    key = keys.get(kid) if isinstance(kid, str) else None
    if not isinstance(key, Ed25519PublicKey) or key_id(key) != kid:
        raise UntrustedKeyError("Недоверенный ключ JWS")
    body = _unb64(payload)
    try:
        key.verify(_unb64(signature), f"{protected}.{payload}".encode("ascii"))
    except InvalidSignature:
        raise SigningError("Неверная подпись JWS") from None
    return _json_object(body)


def _identifier(platform: object, tag: object) -> bool:
    return (isinstance(platform, str) and platform in FILES and isinstance(tag, str) and len(tag) <= 96
            and tag.startswith(platform + "-") and TAG_RE.fullmatch(tag) is not None)


def _integer(value: object) -> bool:
    return type(value) is int and 0 < value <= MAX_JSON_INTEGER


def _matches(pattern: re.Pattern, value: object) -> bool:
    return isinstance(value, str) and pattern.fullmatch(value) is not None


def _validate_artifact(payload: dict) -> None:
    if (type(payload) is not dict or payload.keys() != ARTIFACT_FIELDS
            or not _identifier(payload["platform"], payload["id"])
            or not _integer(payload["published_at"]) or not _integer(payload["size"])
            or not _matches(SHA_RE, payload["sha256"])):
        raise SigningError("Неверные метаданные сборки")


def _https_url(value: object) -> tuple[SplitResult, tuple[str, int]]:
    if (not isinstance(value, str) or not value.startswith("https://") or len(value) > 2048
            or any(not 33 <= ord(char) <= 126 for char in value) or "\\" in value or "#" in value):
        raise SigningError("Неверный адрес обновления")
    try:
        parts = urlsplit(value)
        hostname, port = parts.hostname, parts.port
    except ValueError:
        raise SigningError("Неверный адрес обновления") from None
    if not hostname or not HOST_RE.fullmatch(parts.netloc) or parts.netloc.endswith(":") or port == 0:
        raise SigningError("Неверный адрес обновления")
    return parts, (hostname, port or 443)


def validate_download_url(payload: dict, download_origin: str | None = None) -> None:
    """Проверка точного пути файла и, если указан, доверенного origin."""
    parts, origin = _https_url(payload["url"])
    path = parts.path.split("/")
    if (len(path) != 5 or path[:2] != ["", "downloads"]
            or path[2] not in CHANNELS or CHANNELS.index(path[2]) > CHANNELS.index(payload["channel"])
            or path[3] != payload["artifact_id"] or path[4] != FILES[payload["platform"]]):
        raise SigningError("Адрес не соответствует сборке")
    if download_origin is not None:
        expected, expected_origin = _https_url(download_origin)
        if origin != expected_origin or expected.path not in ("", "/") or expected.query:
            raise SigningError("Недоверенный адрес обновления")


def _validate_decision(payload: dict) -> None:
    if (type(payload) is not dict or payload.keys() != DECISION_FIELDS
            or not _identifier(payload["platform"], payload["artifact_id"])
            or not _matches(SHA_RE, payload["sha256"]) or payload["channel"] not in CHANNELS
            or not _matches(AUDIENCE_RE, payload["audience"])
            or payload["mode"] not in ("normal", "pinned") or type(payload["mandatory"]) is not bool
            or not _integer(payload["revision"]) or not _integer(payload["expires_at"])):
        raise SigningError("Неверное решение о выпуске")
    validate_download_url(payload)


def _validate_flag_value(value: object) -> bool:
    if type(value) is not dict or value.keys() != FLAG_VALUE_FIELDS or not _integer(value["until"]):
        return False
    platforms = value["platforms"]
    return (type(platforms) is list and bool(platforms) and all(type(item) is str for item in platforms)
            and platforms == sorted(set(platforms)) and set(platforms) <= set(FLAG_PLATFORMS))


def _validate_flags(payload: dict) -> None:
    """Формат без проверки срока (его решает клиент). Неизвестные имена флагов формат не отвергает."""
    if (type(payload) is not dict or payload.keys() != FLAGS_FIELDS
            or not _integer(payload["revision"]) or not _integer(payload["issued_at"])
            or not _integer(payload["expires_at"]) or payload["expires_at"] <= payload["issued_at"]):
        raise SigningError("Неверные данные флагов")
    flags = payload["flags"]
    if (type(flags) is not dict or len(flags) > FLAGS_MAX
            or any(not _matches(FLAG_NAME_RE, name) or not _validate_flag_value(value)
                   for name, value in flags.items())):
        raise SigningError("Неверные данные флагов")


def sign_artifact(payload: dict, private_key: Ed25519PrivateKey) -> str:
    _validate_artifact(payload)
    return _sign(payload, private_key, ARTIFACT_TYPE)


def sign_decision(payload: dict, private_key: Ed25519PrivateKey) -> str:
    _validate_decision(payload)
    return _sign(payload, private_key, DECISION_TYPE)


def sign_flags(payload: dict, private_key: Ed25519PrivateKey) -> str:
    _validate_flags(payload)
    return _sign(payload, private_key, FLAGS_TYPE)


def verify_flags(token: str, trusted_decision_keys: Mapping[str, Ed25519PublicKey]) -> dict:
    """Подпись и формат. Срок (`expires_at`), ревизию и `until` проверяет клиент."""
    payload = _verify(token, trusted_decision_keys, FLAGS_TYPE)
    _validate_flags(payload)
    return payload


def verify_artifact(token: str, trusted_artifact_keys: Mapping[str, Ed25519PublicKey]) -> dict:
    payload = _verify(token, trusted_artifact_keys, ARTIFACT_TYPE)
    _validate_artifact(payload)
    return payload


def verify_decision(token: str, trusted_decision_keys: Mapping[str, Ed25519PublicKey], *, now_ms: int) -> dict:
    payload = _verify(token, trusted_decision_keys, DECISION_TYPE)
    _validate_decision(payload)
    if now_ms >= payload["expires_at"]:
        raise SigningError("Срок действия решения истёк")
    return payload


def verify_manifest(
    manifest: dict,
    trusted_artifact_keys: Mapping[str, Ed25519PublicKey],
    trusted_decision_keys: Mapping[str, Ed25519PublicKey],
    *,
    now_ms: int,
    expected_platform: str,
    expected_channel: str,
    expected_audience: str,
    download_origin: str,
) -> tuple[dict, dict]:
    if type(manifest) is not dict or manifest.keys() != {"artifact", "decision"}:
        raise SigningError("Неверный формат манифеста")
    if trusted_artifact_keys.keys() & trusted_decision_keys.keys():
        raise SigningError("Ключи для сборок и решений должны различаться")
    artifact = verify_artifact(manifest["artifact"], trusted_artifact_keys)
    decision = verify_decision(manifest["decision"], trusted_decision_keys, now_ms=now_ms)
    if (artifact["platform"] != expected_platform or decision["platform"] != expected_platform
            or artifact["id"] != decision["artifact_id"] or artifact["sha256"] != decision["sha256"]
            or decision["channel"] != expected_channel or decision["audience"] != expected_audience):
        raise SigningError("Решение не соответствует сборке или запрошенной области")
    validate_download_url(decision, download_origin)
    return artifact, decision
