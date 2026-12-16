import hashlib
import json
from pathlib import Path

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

from sonar import update_signing as signing

VECTORS = json.loads((Path(__file__).resolve().parents[2] / "updates/signing-vectors.json").read_text())


def trusted_keys(role):
    return {
        kid: Ed25519PublicKey.from_public_bytes(signing._unb64(encoded))
        for kid, encoded in VECTORS["keys"][role].items()
    }


@pytest.mark.parametrize("case", VECTORS["cases"], ids=lambda case: case["name"])
def test_shared_manifest_vectors(case):
    def verify():
        return signing.verify_manifest(
            case["manifest"], trusted_keys("artifact"), trusted_keys("decision"),
            now_ms=VECTORS["now_ms"], expected_platform=case["expected_platform"],
            expected_channel=case["expected_channel"], expected_audience=case["expected_audience"],
            download_origin=VECTORS["origin"],
        )

    if not case["valid"]:
        with pytest.raises(signing.SigningError):
            verify()
        return

    artifact, decision = verify()
    asset = signing._unb64(VECTORS["assets"][artifact["platform"]])
    assert artifact["size"] == len(asset)
    assert artifact["sha256"] == hashlib.sha256(asset).hexdigest() == decision["sha256"]
    assert artifact["sha256"] != hashlib.sha256(bytes([asset[0] ^ 1]) + asset[1:]).hexdigest()


@pytest.fixture
def payloads():
    case = VECTORS["cases"][0]
    return {
        role: jwt.decode(case["manifest"][role], next(iter(trusted_keys(role).values())), algorithms=["EdDSA"])
        for role in ("artifact", "decision")
    }


def test_signatures_are_standard_jws(payloads):
    artifact_key, decision_key = Ed25519PrivateKey.generate(), Ed25519PrivateKey.generate()
    artifact = signing.sign_artifact(payloads["artifact"], artifact_key)
    decision = signing.sign_decision(payloads["decision"], decision_key)
    for token, key, role in ((artifact, artifact_key, "artifact"), (decision, decision_key, "decision")):
        assert jwt.get_unverified_header(token) == {
            "alg": "EdDSA", "typ": f"sonar-{role}+jws", "kid": signing.key_id(key.public_key()),
        }
        assert jwt.decode(token, key.public_key(), algorithms=["EdDSA"]) == payloads[role]


@pytest.mark.parametrize(("field", "value"), [
    ("published_at", 1.0), ("published_at", True), ("published_at", -1),
    ("size", 0), ("size", 1 << 53), ("platform", "ios"), ("id", "windows-v1.2.3/extra"),
    ("id", "windows-v١.2.3"), ("sha256", "F" * 64), ("unexpected", True),
])
def test_rejects_malformed_artifact_on_sign_and_verify(payloads, field, value):
    key = Ed25519PrivateKey.generate()
    payload = payloads["artifact"] | {field: value}
    with pytest.raises(signing.SigningError):
        signing.sign_artifact(payload, key)
    token = signing._sign(payload, key, signing.ARTIFACT_TYPE)
    with pytest.raises(signing.SigningError):
        signing.verify_artifact(token, {signing.key_id(key.public_key()): key.public_key()})


@pytest.mark.parametrize(("field", "value"), [
    ("audience", "/accounts/123"), ("audience", ["public"]), ("mode", "rollback"),
    ("mandatory", 1), ("revision", 0), ("expires_at", float(1 << 40)), ("unexpected", True),
    ("url", "http://updates.example.test/downloads/beta/windows-v1.2.3/Sonar-setup.exe"),
    ("url", "https://updates.example.test@other.example.test/downloads/beta/windows-v1.2.3/Sonar-setup.exe"),
    ("url", "https://updates.example.test/downloads/dev/windows-v1.2.3/Sonar-setup.exe"),
    ("url", "https://updates.example.test/downloads/beta/windows-v1.2.4/Sonar-setup.exe"),
    ("url", "https://updates.example.test/downloads/beta/windows-v1.2.3/Sonar.ipa"),
    ("url", "https://updates.example.test/downloads/beta/windows-v1.2.3/Sonar-setup.exe#part"),
    ("url", "https://updates.example.test:0/downloads/beta/windows-v1.2.3/Sonar-setup.exe"),
])
def test_rejects_malformed_decision_on_sign_and_verify(payloads, field, value):
    key = Ed25519PrivateKey.generate()
    payload = payloads["decision"] | {field: value}
    with pytest.raises(signing.SigningError):
        signing.sign_decision(payload, key)
    token = signing._sign(payload, key, signing.DECISION_TYPE)
    with pytest.raises(signing.SigningError):
        signing.verify_decision(token, {signing.key_id(key.public_key()): key.public_key()}, now_ms=VECTORS["now_ms"])


def test_rejects_duplicate_fields_with_valid_signature(payloads):
    key = Ed25519PrivateKey.generate()
    protected = signing._encode({"alg": "EdDSA", "kid": signing.key_id(key.public_key()), "typ": signing.ARTIFACT_TYPE})
    payload = '{"size":42,' + json.dumps(payloads["artifact"])[1:]
    message = f"{protected}.{signing._b64(payload.encode('ascii'))}"
    token = f"{message}.{signing._b64(key.sign(message.encode('ascii')))}"
    with pytest.raises(signing.SigningError):
        signing.verify_artifact(token, {signing.key_id(key.public_key()): key.public_key()})


def test_rejects_key_reuse_across_roles(payloads):
    key = Ed25519PrivateKey.generate()
    keys = {signing.key_id(key.public_key()): key.public_key()}
    manifest = {
        "artifact": signing.sign_artifact(payloads["artifact"], key),
        "decision": signing.sign_decision(payloads["decision"], key),
    }
    with pytest.raises(signing.SigningError):
        signing.verify_manifest(
            manifest, keys, keys, now_ms=VECTORS["now_ms"],
            expected_platform="windows", expected_channel="beta", expected_audience="example-test-scope",
            download_origin=VECTORS["origin"],
        )
