"""Общие тест-векторы подписанных флагов функций для Windows, iOS и Android: `updates/flags-vectors.json`.

Ключ ТЕСТОВЫЙ и детерминированный (seed = sha256 от строки ниже), в файл идёт только открытый ключ. Подпись Ed25519
детерминирована, поэтому повторный запуск даёт тот же файл (это проверяет `server/tests/test_feature_flags.py`).

    python server/tools/gen_flags_vectors.py          # перезаписать updates/flags-vectors.json
    python server/tools/gen_flags_vectors.py --print  # только вывести

`disabled_platform` и `accepts` — эталон правил клиента (docs/API.md, `GET /config`); клиенты повторяют их и сверяются
с векторами.
"""
from __future__ import annotations

import base64
import hashlib
import json
import sys
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "server"))

from sonar import update_signing as signing  # noqa: E402

OUTPUT = ROOT / "updates" / "flags-vectors.json"
NOW_MS = 1_800_000_000_000
HOUR = 3_600_000
DAY = 24 * HOUR
TTL = 72 * HOUR
KNOWN_FLAGS = ("blend",)
PLATFORMS = ("windows", "ios", "android")
ALL = ["android", "ios", "windows"]
MAX_INT = signing.MAX_JSON_INTEGER   # 2^53 − 1


def test_key(label: bytes) -> Ed25519PrivateKey:
    return Ed25519PrivateKey.from_private_bytes(hashlib.sha256(label).digest())


TRUSTED = test_key(b"sonar-flags-test-vector-key")
FOREIGN = test_key(b"sonar-flags-test-vector-foreign-key")


def disabled_platform(payload: dict, platform: str, now_ms: int) -> list[str]:
    """Какие известные клиенту флаги выключают функцию на платформе сейчас. Документ просрочен — ничего."""
    if now_ms >= payload["expires_at"]:
        return []
    return sorted(name for name, value in payload["flags"].items()
                  if name in KNOWN_FLAGS and platform in value["platforms"] and now_ms < value["until"])


def accepts(stored: dict | None, payload: dict) -> bool:
    """Правило ревизий (подпись и формат уже проверены): младшую не принимать никогда."""
    if stored is None:
        return True
    return (payload["revision"] > stored["revision"]
            or (payload["revision"] == stored["revision"] and payload["issued_at"] >= stored["issued_at"]))


def payload_of(revision: int, issued_at: int, flags: dict, expires_at: int | None = None) -> dict:
    return {"revision": revision, "issued_at": issued_at,
            "expires_at": issued_at + TTL if expires_at is None else expires_at, "flags": flags}


def blend(platforms: list[str], until: int) -> dict:
    return {"blend": {"platforms": platforms, "until": until}}


def _forge(payload: dict, key: Ed25519PrivateKey, typ: str = signing.FLAGS_TYPE) -> str:
    """Подпись без проверки формата: для заведомо неверных документов."""
    return signing._sign(payload, key, typ)


def _forge_text(body: str, key: Ed25519PrivateKey = TRUSTED) -> str:
    """Подпись произвольного текста данных (не через `json.dumps`): повторы ключей и ведущие нули иначе не выразить."""
    protected = signing._encode({"alg": "EdDSA", "kid": signing.key_id(key.public_key()), "typ": signing.FLAGS_TYPE})
    message = f"{protected}.{signing._b64(body.encode('ascii'))}"
    return f"{message}.{signing._b64(key.sign(message.encode('ascii')))}"


def _with_foreign_signature(token: str) -> str:
    head, body, _ = token.split(".")
    return f"{head}.{body}.{signing._b64(FOREIGN.sign(f'{head}.{body}'.encode('ascii')))}"


def _raw_document(*, revision: str = "R", issued_at: str = "I", expires_at: str = "E", flags: str = "F",
                  extra: str = "") -> str:
    """Данные флагов строкой: числа и объект флагов — готовым текстом (подставляются вместо R, I, E, F)."""
    values = {"revision": revision, "issued_at": issued_at, "expires_at": expires_at, "flags": flags}
    return "{" + ",".join(f'"{name}":{values[name]}' for name in values) + extra + "}"


def _case(name: str, token: str, payload: dict | None, valid: bool) -> dict:
    case = {"name": name, "token": token, "valid": valid}
    if valid:
        case["revision"] = payload["revision"]
    case["disabled_at_now"] = {platform: disabled_platform(payload, platform, NOW_MS) if valid else []
                               for platform in PLATFORMS}
    return case


def build() -> dict:
    rev = NOW_MS - 10 * HOUR
    issued = NOW_MS - HOUR
    ok = payload_of(rev, issued, blend(ALL, NOW_MS + DAY))
    ok_token = signing.sign_flags(ok, TRUSTED)
    cases = [_case("valid_blend", ok_token, ok, True)]

    cases.append(_case("foreign_signature", _with_foreign_signature(ok_token), ok, False))
    cases.append(_case("untrusted_key", _forge(ok, FOREIGN), ok, False))
    cases.append(_case("decision_type_instead_of_flags", _forge(ok, TRUSTED, signing.DECISION_TYPE), ok, False))
    cases.append(_case("extra_field", _forge({**ok, "extra": 1}, TRUSTED), ok, False))
    cases.append(_case("expires_not_after_issued", _forge({**ok, "expires_at": issued}, TRUSTED), ok, False))
    cases.append(_case("platforms_unsorted", _forge(
        {**ok, "flags": blend(["windows", "ios"], NOW_MS + DAY)}, TRUSTED), ok, False))
    cases.append(_case("platforms_empty", _forge({**ok, "flags": blend([], NOW_MS + DAY)}, TRUSTED), ok, False))

    unknown = payload_of(rev, issued, {**blend(ALL, NOW_MS + DAY),
                                       "future_feature": {"platforms": ["ios"], "until": NOW_MS + DAY}})
    cases.append(_case("unknown_flag_is_skipped", signing.sign_flags(unknown, TRUSTED), unknown, True))

    past = payload_of(rev, issued, blend(ALL, NOW_MS - 1))
    cases.append(_case("until_in_past", signing.sign_flags(past, TRUSTED), past, True))
    edge_until = payload_of(rev, issued, blend(ALL, NOW_MS))
    cases.append(_case("until_equals_now", signing.sign_flags(edge_until, TRUSTED), edge_until, True))

    stale = payload_of(rev, NOW_MS - 80 * HOUR, blend(ALL, NOW_MS + DAY))
    cases.append(_case("document_expired", signing.sign_flags(stale, TRUSTED), stale, True))
    edge_expiry = payload_of(rev, issued, blend(ALL, NOW_MS + DAY), expires_at=NOW_MS)
    cases.append(_case("expires_at_equals_now", signing.sign_flags(edge_expiry, TRUSTED), edge_expiry, True))

    ios_only = payload_of(rev, issued, blend(["ios"], NOW_MS + DAY))
    cases.append(_case("ios_only", signing.sign_flags(ios_only, TRUSTED), ios_only, True))

    cases.extend(_format_cases(rev, issued))

    return {
        "note": "ТЕСТОВЫЙ ключ: seed = sha256(b\"sonar-flags-test-vector-key\"). Только для тестов, на сервере не используется. "
                "Файл создаёт server/tools/gen_flags_vectors.py, руками не править.",
        "now_ms": NOW_MS,
        "known_flags": list(KNOWN_FLAGS),
        "keys": {signing.key_id(TRUSTED.public_key()): signing._b64(TRUSTED.public_key().public_bytes_raw())},
        "cases": cases,
        "sequences": sequences(),
    }


def _format_cases(rev: int, issued: int) -> list[dict]:
    """Документы с ВЕРНОЙ подписью доверенного ключа, которые отвергает только формат (клиент проверяет и это)."""
    until = NOW_MS + DAY
    flags = blend(ALL, until)
    entry = {"platforms": ["ios"], "until": until}
    ok = payload_of(rev, issued, flags)
    entry_text = f'{{"platforms":["ios"],"until":{until}}}'
    flags_text = f'{{"blend":{entry_text}}}'
    raw = {"revision": str(rev), "issued_at": str(issued), "expires_at": str(issued + TTL), "flags": flags_text}

    def invalid(name: str, token: str) -> dict:
        return _case(name, token, None, False)

    def with_flags(value: dict) -> str:
        return _forge(payload_of(rev, issued, value), TRUSTED)

    cases = [
        invalid("flag_name_uppercase", with_flags({"Blend": entry})),
        invalid("flag_name_starts_with_digit", with_flags({"1blend": entry})),
        invalid("flag_name_with_hyphen", with_flags({"blend-x": entry})),
        invalid("flag_name_empty", with_flags({"": entry})),
        invalid("flag_name_33_chars", with_flags({"a" * 33: entry})),
        invalid("flags_33_entries", with_flags({f"f{n}": entry for n in range(33)})),
        invalid("revision_zero", _forge(payload_of(0, issued, flags), TRUSTED)),
        invalid("revision_above_2_53_minus_1", _forge(payload_of(MAX_INT + 1, issued, flags), TRUSTED)),
        invalid("issued_at_above_2_53_minus_1", _forge(payload_of(rev, MAX_INT + 1, flags, MAX_INT + 2), TRUSTED)),
        invalid("expires_at_above_2_53_minus_1", _forge(payload_of(rev, issued, flags, MAX_INT + 1), TRUSTED)),
        invalid("revision_fractional", _forge({**ok, "revision": 1.5}, TRUSTED)),
        invalid("issued_at_fractional", _forge({**ok, "issued_at": issued + 0.5}, TRUSTED)),
        invalid("expires_at_fractional", _forge({**ok, "expires_at": issued + TTL + 0.5}, TRUSTED)),
        invalid("until_fractional", with_flags({"blend": {**entry, "until": until + 0.5}})),
        invalid("revision_float_with_zero_fraction", _forge_text(_raw_document(**{**raw, "revision": f"{rev}.0"}))),
        invalid("platform_unknown", with_flags({"blend": {**entry, "platforms": ["linux"]}})),
        invalid("platforms_repeated_entry", with_flags({"blend": {**entry, "platforms": ["ios", "ios"]}})),
        invalid("flag_name_repeated", _forge_text(_raw_document(
            **{**raw, "flags": f'{{"blend":{entry_text},"blend":{{"platforms":["windows"],"until":{until}}}}}'}))),
        invalid("top_level_field_repeated", _forge_text(_raw_document(**raw, extra=f',"revision":{rev}'))),
        invalid("flag_field_repeated", _forge_text(_raw_document(**{
            **raw, "flags": f'{{"blend":{{"platforms":["ios"],"until":{until},"until":{until}}}}}'}))),
        invalid("revision_leading_zero", _forge_text(_raw_document(**{**raw, "revision": f"0{rev}"}))),
        invalid("until_leading_zero", _forge_text(_raw_document(**{
            **raw, "flags": f'{{"blend":{{"platforms":["ios"],"until":0{until}}}}}'}))),
    ]

    limit_names = {f"f{n}": entry for n in range(31)} | {"blend": entry}   # ровно 32 флага
    long_name = {"a" * 32: {"platforms": ALL, "until": until}}
    for name, payload in (("flags_32_entries_is_valid", payload_of(rev, issued, limit_names)),
                          ("flag_name_32_chars_is_valid", payload_of(rev, issued, long_name)),
                          ("revision_2_53_minus_1_is_valid", payload_of(MAX_INT, issued, flags))):
        cases.append(_case(name, signing.sign_flags(payload, TRUSTED), payload, True))
    return cases


def sequences() -> list[dict]:
    def doc(revision: int, issued_at: int) -> tuple[str, dict]:
        payload = payload_of(revision, issued_at, blend(ALL, NOW_MS + DAY))
        return signing.sign_flags(payload, TRUSTED), payload

    older, older_p = doc(NOW_MS - 5 * HOUR, NOW_MS - 5 * HOUR)
    newer, newer_p = doc(NOW_MS - 4 * HOUR, NOW_MS - 4 * HOUR)
    early, early_p = doc(NOW_MS - 3 * HOUR, NOW_MS - 3 * HOUR)
    late, late_p = doc(NOW_MS - 3 * HOUR, NOW_MS - 2 * HOUR)
    bad_signature = _with_foreign_signature(doc(NOW_MS - HOUR, NOW_MS - HOUR)[0])   # ревизия новее всех: принять нельзя

    def seq(name: str, items: list[tuple[str, dict | None]]) -> dict:   # None — документ не проходит проверку
        stored = None
        for token, payload in items:
            if payload is not None and accepts(stored, payload):
                stored = payload
        return {"name": name, "tokens": [token for token, _ in items],
                "accepted_revision_after": stored["revision"], "accepted_issued_at_after": stored["issued_at"]}

    return [
        seq("newer_revision_after_older_is_accepted", [(older, older_p), (newer, newer_p)]),
        seq("older_revision_after_newer_is_rejected", [(newer, newer_p), (older, older_p)]),
        seq("same_revision_later_issued_at_is_accepted", [(early, early_p), (late, late_p)]),
        seq("same_revision_earlier_issued_at_is_rejected", [(late, late_p), (early, early_p)]),
        seq("invalid_token_does_not_change_state", [(newer, newer_p), (bad_signature, None)]),
    ]


def render() -> str:
    return json.dumps(build(), ensure_ascii=False, indent=2) + "\n"


if __name__ == "__main__":
    text = render()
    if "--print" in sys.argv[1:]:
        sys.stdout.write(text)
    else:
        OUTPUT.write_text(text, encoding="utf-8")
        print(f"записан {OUTPUT.relative_to(ROOT)}")
