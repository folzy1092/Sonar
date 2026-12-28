import importlib.util
import json
import logging
from pathlib import Path

import pytest
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from fastapi.testclient import TestClient

from sonar import feature_flags as ff
from sonar import update_keys, update_signing as signing
from sonar.config import Settings
from sonar.db import now_ms
from sonar.feature_flags import DAY_MS, FlagError
from sonar.update_signing import SigningError, UntrustedKeyError
from sonar.web import create_app

ROOT = Path(__file__).resolve().parents[2]
VECTORS = json.loads((ROOT / "updates/flags-vectors.json").read_text(encoding="utf-8"))
NOW = 1_800_000_000_000
ALL = ["android", "ios", "windows"]


def _generator():
    spec = importlib.util.spec_from_file_location("gen_flags_vectors", ROOT / "server/tools/gen_flags_vectors.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def keys_of(private: Ed25519PrivateKey) -> dict:
    return {signing.key_id(private.public_key()): private.public_key()}


@pytest.fixture
def key():
    return Ed25519PrivateKey.generate()


def payload(**over):
    base = {"revision": NOW, "issued_at": NOW, "expires_at": NOW + 1000,
            "flags": {"blend": {"platforms": ALL, "until": NOW + 5}}}
    return {**base, **over}


def put(con, name="blend", platforms=None, until=NOW + DAY_MS, now=NOW, reason="сбой сведения"):
    return ff.set_flag(con, name, platforms or ALL, until, by="1", reason=reason, now=now)


def code(call) -> str:
    with pytest.raises(FlagError) as error:
        call()
    return error.value.code


# --- формат и подпись -------------------------------------------------------------------------------------------

def test_sign_and_verify_roundtrip(key):
    token = signing.sign_flags(payload(), key)
    assert signing.verify_flags(token, keys_of(key)) == payload()


def test_header_has_flags_type(key):
    header = json.loads(signing._unb64(signing.sign_flags(payload(), key).split(".")[0]))
    assert header["typ"] == "sonar-flags+jws" and header["alg"] == "EdDSA"
    assert header["kid"] == signing.key_id(key.public_key())


def test_corrupted_signature_is_rejected(key):
    head, body, sig = signing.sign_flags(payload(), key).split(".")
    broken = f"{head}.{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}"
    with pytest.raises(SigningError):
        signing.verify_flags(broken, keys_of(key))


def test_tampered_payload_is_rejected(key):
    head, _, sig = signing.sign_flags(payload(), key).split(".")
    with pytest.raises(SigningError):
        signing.verify_flags(f"{head}.{signing._encode(payload(revision=NOW + 1))}.{sig}", keys_of(key))


def test_untrusted_key_is_rejected(key):
    with pytest.raises(UntrustedKeyError):
        signing.verify_flags(signing.sign_flags(payload(), key), keys_of(Ed25519PrivateKey.generate()))


def test_decision_type_is_not_flags(key):
    token = signing._sign(payload(), key, signing.DECISION_TYPE)
    with pytest.raises(SigningError):
        signing.verify_flags(token, keys_of(key))


def test_verify_does_not_check_expiry(key):
    token = signing.sign_flags(payload(expires_at=NOW + 1), key)
    assert signing.verify_flags(token, keys_of(key))["expires_at"] == NOW + 1


def test_unknown_flag_name_is_allowed(key):
    flags = {"future_thing": {"platforms": ["ios"], "until": NOW + 1}}
    assert signing.verify_flags(signing.sign_flags(payload(flags=flags), key), keys_of(key))["flags"] == flags


@pytest.mark.parametrize("bad", [
    payload(extra=1),
    {k: v for k, v in payload().items() if k != "revision"},
    payload(revision=0), payload(revision=True), payload(revision=1 << 53), payload(revision="1"),
    payload(issued_at=-1), payload(expires_at=NOW), payload(expires_at=NOW - 1),
    payload(flags=[]), payload(flags={"Blend": {"platforms": ["ios"], "until": 1}}),
    payload(flags={"1blend": {"platforms": ["ios"], "until": 1}}),
    payload(flags={"a" * 33: {"platforms": ["ios"], "until": 1}}),
    payload(flags={f"f{i}": {"platforms": ["ios"], "until": 1} for i in range(33)}),
    payload(flags={"blend": {"platforms": ["ios"]}}),
    payload(flags={"blend": {"platforms": ["ios"], "until": 1, "x": 1}}),
    payload(flags={"blend": {"platforms": [], "until": 1}}),
    payload(flags={"blend": {"platforms": ["windows", "ios"], "until": 1}}),
    payload(flags={"blend": {"platforms": ["ios", "ios"], "until": 1}}),
    payload(flags={"blend": {"platforms": ["linux"], "until": 1}}),
    payload(flags={"blend": {"platforms": ["ios"], "until": 0}}),
    payload(flags={"blend": {"platforms": ["ios"], "until": 1.5}}),
    payload(flags={"blend": {"platforms": "ios", "until": 1}}),
])
def test_bad_format_is_rejected_on_sign_and_verify(key, bad):
    with pytest.raises(SigningError):
        signing.sign_flags(bad, key)
    with pytest.raises(SigningError):
        signing.verify_flags(signing._sign(bad, key, signing.FLAGS_TYPE), keys_of(key))


def test_thirty_two_flags_are_allowed(key):
    flags = {f"f{i}": {"platforms": ["ios"], "until": 1} for i in range(32)}
    assert len(signing.verify_flags(signing.sign_flags(payload(flags=flags), key), keys_of(key))["flags"]) == 32


# --- реестр и ошибки --------------------------------------------------------------------------------------------

def test_registry_has_blend():
    flag = ff.REGISTRY["blend"]
    assert (flag.title, flag.platforms, flag.safe, flag.max_days, flag.owner) == (
        "Сведение треков", ("android", "ios", "windows"), "enabled", 14, "Folzy")
    with pytest.raises(Exception):
        flag.owner = "x"


def test_set_flag_writes_normalized_revision(con):
    revision = put(con, platforms=["windows", "ios", "ios"])
    cur = ff.current(con)
    assert cur["revision"] == revision
    assert cur["flags"] == {"blend": {"platforms": ["ios", "windows"], "until": NOW + DAY_MS}}
    assert (cur["reason"], cur["created_by"], cur["created_at"], cur["rollback_of"]) == ("сбой сведения", "1", NOW, None)


def test_current_is_none_without_revisions(con):
    assert ff.current(con) is None


@pytest.mark.parametrize("call,expected", [
    (lambda con: ff.set_flag(con, "nope", ALL, NOW + 1, by="1", reason="r", now=NOW), "unknown_flag"),
    (lambda con: ff.set_flag(con, "blend", ["linux"], NOW + 1, by="1", reason="r", now=NOW), "bad_platform"),
    (lambda con: ff.set_flag(con, "blend", [], NOW + 1, by="1", reason="r", now=NOW), "bad_platform"),
    (lambda con: ff.set_flag(con, "blend", ALL, NOW, by="1", reason="r", now=NOW), "bad_until"),
    (lambda con: ff.set_flag(con, "blend", ALL, NOW + 14 * DAY_MS + 1, by="1", reason="r", now=NOW), "bad_until"),
    (lambda con: ff.set_flag(con, "blend", ALL, NOW + 1, by="1", reason="  ", now=NOW), "no_reason"),
    (lambda con: ff.set_flag(con, "blend", ALL, NOW + 1, by="1", reason="x" * 501, now=NOW), "no_reason"),
    (lambda con: ff.clear_flag(con, "nope", by="1", reason="r", now=NOW), "unknown_flag"),
    (lambda con: ff.clear_flag(con, "blend", by="1", reason="", now=NOW), "no_reason"),
    (lambda con: ff.rollback(con, by="1", reason="", now=NOW), "no_reason"),
    (lambda con: ff.rollback(con, by="1", reason="r", now=NOW), "nothing_to_rollback"),
])
def test_errors(con, call, expected):
    assert code(lambda: call(con)) == expected
    assert ff.current(con) is None


def test_max_days_boundary_is_allowed(con):
    put(con, until=NOW + 14 * DAY_MS)
    assert ff.current(con)["flags"]["blend"]["until"] == NOW + 14 * DAY_MS


def test_reason_of_500_chars_is_allowed(con):
    put(con, reason="x" * 500)


def test_clear_flag_removes_it(con):
    put(con)
    ff.clear_flag(con, "blend", by="1", reason="починили", now=NOW + 10)
    assert ff.current(con)["flags"] == {}


# --- ревизии, откат, история ------------------------------------------------------------------------------------

def test_revision_is_now_when_clock_moves_forward(con):
    assert put(con, now=NOW) == NOW
    assert put(con, now=NOW + 5000) == NOW + 5000


def test_revision_is_monotonic_when_clock_goes_back(con):
    first = put(con, now=NOW)
    second = put(con, now=NOW - 10 * DAY_MS, until=NOW - 10 * DAY_MS + 1000)   # БД восстановили, часы позади
    third = put(con, now=NOW)
    assert first < second < third == first + 2


def test_revision_is_monotonic_within_same_millisecond(con):
    assert [put(con), put(con), put(con)] == [NOW, NOW + 1, NOW + 2]


def test_rollback_restores_previous_flags(con):
    put(con, now=NOW)
    ff.clear_flag(con, "blend", by="1", reason="r", now=NOW + 10)
    revision = ff.rollback(con, by="2", reason="вернули", now=NOW + 20)
    cur = ff.current(con)
    assert cur["revision"] == revision and cur["rollback_of"] == NOW + 10
    assert cur["flags"] == {"blend": {"platforms": ALL, "until": NOW + DAY_MS}} and cur["created_by"] == "2"


def test_rollback_with_single_revision_fails(con):
    put(con)
    assert code(lambda: ff.rollback(con, by="1", reason="r", now=NOW + 1)) == "nothing_to_rollback"
    assert len(ff.history(con, 10)) == 1


def test_history_newest_first_and_limited(con):
    for step in range(3):
        put(con, now=NOW + step * 10)
    assert [row["revision"] for row in ff.history(con, 2)] == [NOW + 20, NOW + 10]
    assert len(ff.history(con, 0)) == 1 and len(ff.history(con, 10_000)) == 3


# --- подпись документа ------------------------------------------------------------------------------------------

def test_token_none_without_key_or_revisions(con, key):
    assert ff.token(con, key, NOW) is None
    put(con)
    assert ff.token(con, None, NOW) is None


def test_token_contents(con, key):
    revision = put(con, platforms=["ios"], until=NOW + 1000)
    doc = signing.verify_flags(ff.token(con, key, NOW + 7), keys_of(key))
    assert doc == {"revision": revision, "issued_at": NOW + 7, "expires_at": NOW + 7 + 72 * 3_600_000,
                   "flags": {"blend": {"platforms": ["ios"], "until": NOW + 1000}}}


def test_token_drops_expired_flags_without_new_revision(con, key):
    revision = put(con, until=NOW + 1000)
    before = ff.token(con, key, NOW + 999)
    assert signing.verify_flags(before, keys_of(key))["flags"] != {}
    doc = signing.verify_flags(ff.token(con, key, NOW + 1000), keys_of(key))   # until <= now
    assert doc["flags"] == {} and doc["revision"] == revision
    assert ff.current(con)["revision"] == revision


def test_token_skips_flags_unknown_to_registry(con, key):
    put(con)
    con.execute("UPDATE feature_flag_revisions SET flags_json = ?",
                (json.dumps({"gone": {"platforms": ["ios"], "until": NOW + DAY_MS}}),))
    assert signing.verify_flags(ff.token(con, key, NOW), keys_of(key))["flags"] == {}


# --- GET /config ------------------------------------------------------------------------------------------------

@pytest.fixture
def api(con, tmp_path):
    return create_app(con, Settings(data_dir=tmp_path))


def test_config_has_signed_flags_with_key(api, con, key, monkeypatch):
    monkeypatch.setattr(update_keys, "decision_key", lambda: key)
    now = now_ms()
    put(con, now=now, until=now + DAY_MS)
    with TestClient(api, base_url="http://testserver") as client:
        body = client.get("/api/config").json()
    assert signing.verify_flags(body["feature_flags"], keys_of(key))["flags"]["blend"]["platforms"] == ALL
    assert "maintenance" in body and "room_limit" in body


def test_config_without_key_has_no_field(api, con, monkeypatch):
    monkeypatch.setattr(update_keys, "decision_key", lambda: None)
    put(con)
    with TestClient(api, base_url="http://testserver") as client:
        body = client.get("/api/config").json()
    assert "feature_flags" not in body and "maintenance" in body


def test_config_without_revisions_has_no_field(api, key, monkeypatch):
    monkeypatch.setattr(update_keys, "decision_key", lambda: key)
    with TestClient(api, base_url="http://testserver") as client:
        assert "feature_flags" not in client.get("/api/config").json()


def test_config_survives_signing_failure(api, con, monkeypatch, caplog):
    def broken():
        raise SigningError("секретные детали")
    monkeypatch.setattr(update_keys, "decision_key", broken)
    put(con)
    with caplog.at_level(logging.WARNING), TestClient(api, base_url="http://testserver") as client:
        response = client.get("/api/config")
    assert response.status_code == 200 and "feature_flags" not in response.json()
    assert "секретные детали" not in caplog.text and "feature_flags" in caplog.text


# --- общие векторы ----------------------------------------------------------------------------------------------

def vector_keys() -> dict:
    return {kid: Ed25519PublicKey.from_public_bytes(signing._unb64(pub)) for kid, pub in VECTORS["keys"].items()}


def test_vectors_match_generator():
    assert _generator().render() == (ROOT / "updates/flags-vectors.json").read_text(encoding="utf-8")


def test_vectors_mention_test_key_and_hold_no_private_data():
    assert "ТЕСТОВЫЙ" in VECTORS["note"]
    assert set(VECTORS) == {"note", "now_ms", "known_flags", "keys", "cases", "sequences"}


def client_disabled(doc: dict, platform: str, now: int) -> list[str]:
    """Правило клиента из API.md, записанное независимо от генератора."""
    if not now < doc["expires_at"]:
        return []
    return sorted(name for name, flag in doc["flags"].items()
                  if name in VECTORS["known_flags"] and platform in flag["platforms"] and now < flag["until"])


@pytest.mark.parametrize("case", VECTORS["cases"], ids=lambda case: case["name"])
def test_vector_case(case):
    if not case["valid"]:
        with pytest.raises(SigningError):
            signing.verify_flags(case["token"], vector_keys())
        assert all(names == [] for names in case["disabled_at_now"].values())
        return
    doc = signing.verify_flags(case["token"], vector_keys())
    assert doc["revision"] == case["revision"]
    assert case["disabled_at_now"] == {p: client_disabled(doc, p, VECTORS["now_ms"]) for p in ("windows", "ios", "android")}


SIGNATURE_CASES = {"foreign_signature", "untrusted_key", "decision_type_instead_of_flags"}
FORMAT_CASES = {
    "flag_name_uppercase", "flag_name_starts_with_digit", "flag_name_with_hyphen", "flag_name_empty", "flag_name_33_chars",
    "flags_33_entries", "revision_zero", "revision_above_2_53_minus_1", "issued_at_above_2_53_minus_1",
    "expires_at_above_2_53_minus_1", "revision_fractional", "issued_at_fractional", "expires_at_fractional",
    "until_fractional", "revision_float_with_zero_fraction", "platform_unknown", "platforms_repeated_entry",
    "flag_name_repeated", "top_level_field_repeated", "flag_field_repeated", "revision_leading_zero", "until_leading_zero"}


def has_trusted_signature(token: str) -> bool:
    """Подпись и заголовок настоящие: токен отвергнут может быть только по содержимому."""
    protected, body, signature = token.split(".")
    header = json.loads(signing._unb64(protected))
    public = vector_keys().get(header["kid"])
    if public is None or header["typ"] != signing.FLAGS_TYPE:
        return False
    try:
        public.verify(signing._unb64(signature), f"{protected}.{body}".encode("ascii"))
    except InvalidSignature:
        return False
    return True


def test_format_vectors_are_properly_signed_and_rejected_only_by_format():
    by_name = {case["name"]: case for case in VECTORS["cases"]}
    assert FORMAT_CASES <= by_name.keys()
    for name in FORMAT_CASES:
        case = by_name[name]
        assert case["valid"] is False and has_trusted_signature(case["token"]), name
        with pytest.raises(SigningError):
            signing.verify_flags(case["token"], vector_keys())
    for name in SIGNATURE_CASES:
        assert not has_trusted_signature(by_name[name]["token"]), name


def test_format_vector_boundaries_are_valid():
    by_name = {case["name"]: case for case in VECTORS["cases"]}
    for name in ("flags_32_entries_is_valid", "flag_name_32_chars_is_valid", "revision_2_53_minus_1_is_valid"):
        assert by_name[name]["valid"] is True, name
    assert by_name["revision_2_53_minus_1_is_valid"]["revision"] == (1 << 53) - 1


def test_vector_cases_cover_required_scenarios():
    names = {case["name"] for case in VECTORS["cases"]}
    assert {"valid_blend", "foreign_signature", "untrusted_key", "decision_type_instead_of_flags", "extra_field",
            "unknown_flag_is_skipped", "until_in_past", "document_expired", "ios_only"} <= names
    by_name = {case["name"]: case for case in VECTORS["cases"]}
    assert by_name["valid_blend"]["disabled_at_now"]["windows"] == ["blend"]
    assert by_name["ios_only"]["disabled_at_now"] == {"windows": [], "ios": ["blend"], "android": []}


@pytest.mark.parametrize("sequence", VECTORS["sequences"], ids=lambda sequence: sequence["name"])
def test_vector_sequence(sequence):
    stored = None
    for token in sequence["tokens"]:
        try:
            doc = signing.verify_flags(token, vector_keys())
        except SigningError:
            continue
        if stored is None or doc["revision"] > stored["revision"] or (
                doc["revision"] == stored["revision"] and doc["issued_at"] >= stored["issued_at"]):
            stored = doc
    assert (stored["revision"], stored["issued_at"]) == (
        sequence["accepted_revision_after"], sequence["accepted_issued_at_after"])


def test_macos_uses_existing_desktop_policy(con):
    put(con, platforms=["windows"])
    assert ff.is_disabled(con, "blend", "macos", now=NOW)
    assert not ff.is_disabled(con, "blend", "ios", now=NOW)
    assert not ff.is_disabled(con, "blend", "macos", now=NOW + DAY_MS)
