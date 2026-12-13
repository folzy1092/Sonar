"""Подпись `subscription` в `/me`: проверяется открытым ключом, любая правка поля ломает подпись."""
import sqlite3

import pytest

from sonar import subsign
from sonar.db import SCHEMA


@pytest.fixture
def con():
    c = sqlite3.connect(":memory:")
    c.row_factory = sqlite3.Row
    c.executescript(SCHEMA)
    return c


SUB = {"deep": True, "plan": "echo", "until": 1_796_000_000_000, "via": "own", "limits": False, "dev": False}


def test_signed_subscription_verifies(con):
    signed = subsign.sign(con, "u1", SUB, now=1_700_000_000_000)
    assert signed["iat"] == 1_700_000_000_000
    assert subsign.verify(subsign.public_key(con), "u1", signed)


def test_any_edit_breaks_signature(con):
    key = subsign.public_key(con)
    signed = subsign.sign(con, "u1", {"deep": False, "plan": None, "until": None, "via": None, "limits": False, "dev": False})
    assert subsign.verify(key, "u1", signed)
    for field, value in [("deep", True), ("until", 59_000_000_000_000), ("plan", "fleet"), ("via", "own"), ("limits", True), ("dev", True),
                         ("iat", signed["iat"] + 1)]:
        assert not subsign.verify(key, "u1", {**signed, field: value}), field


def test_signature_is_bound_to_the_user(con):
    signed = subsign.sign(con, "u1", SUB)
    assert not subsign.verify(subsign.public_key(con), "u2", signed)


def test_missing_or_garbage_signature_is_rejected(con):
    key = subsign.public_key(con)
    assert not subsign.verify(key, "u1", dict(SUB))
    assert not subsign.verify(key, "u1", {**SUB, "iat": 1, "sig": "!!!"})


def test_key_is_created_once(con):
    assert subsign.public_key(con) == subsign.public_key(con)
