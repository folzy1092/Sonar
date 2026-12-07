"""Кто какой канал сборок видит (WEB_ACCOUNT Э9): dev → beta → release.

- **dev** — аккаунты разработчиков: флаг `users.dev` или логин из `SONAR_DEV_USERS` (через запятую; по умолчанию
  `folzy`; нет `SONAR_DEV_USERS` — читается прежнее `SONAR_BETA_USERS`). Видят всё, что собрал CI.
- **beta** — флаг `users.beta`, его владелец выдаёт по логину (`grant_beta`). Видят бету и релиз.
- **release** — все остальные и запросы без сессии.
Забаненный видит только релиз.
"""
from __future__ import annotations

import os
import sqlite3
from typing import TYPE_CHECKING

from .builds import BuildError
from .db import tx

if TYPE_CHECKING:
    from .accounts import User

DEV_DEFAULT = "folzy"
RELEASE_ONLY = ("release",)
BETA_UP = ("beta", "release")
DEV_UP = ("dev", "beta", "release")


def dev_logins() -> set[str]:
    """Логины разработчиков из окружения (`SONAR_DEV_USERS`, иначе `SONAR_BETA_USERS`, иначе владелец `folzy`)."""
    raw = os.environ.get("SONAR_DEV_USERS")
    if raw is None:
        raw = os.environ.get("SONAR_BETA_USERS", DEV_DEFAULT)
    return {x.strip().lower() for x in raw.split(",") if x.strip()}


def channels_for(con: sqlite3.Connection, user: User | None) -> list[str]:
    """Каналы, доступные человеку, от старшего к младшему. Нет сессии или забанен — только `release`."""
    if user is None:
        return list(RELEASE_ONLY)
    row = con.execute("SELECT login, dev, beta, banned FROM users WHERE id = ?", (user.id,)).fetchone()
    if row is None or row["banned"]:
        return list(RELEASE_ONLY)
    if row["dev"] or row["login"].lower() in dev_logins():
        return list(DEV_UP)
    return list(BETA_UP if row["beta"] else RELEASE_ONLY)


def _user(row: sqlite3.Row | None) -> User | None:
    from .accounts import User
    return User.of(row)


def grant_beta(con: sqlite3.Connection, login: str, on: bool, admin: str) -> User:
    """Выдать (`on`) или забрать бету у аккаунта по логину (`@` и регистр не важны). Нет такого — `BuildError("no_user")`.
    Пишет в журнал админки `beta_grant` / `beta_revoke`."""
    from .admin import users as admin_users
    row = con.execute("SELECT * FROM users WHERE lower(login) = ?", (login.strip().lstrip("@").lower(),)).fetchone()
    user = _user(row)
    if user is None:
        raise BuildError("no_user")
    with tx(con):
        con.execute("UPDATE users SET beta = ? WHERE id = ?", (int(on), user.id))
        admin_users.audit(con, admin, "beta_grant" if on else "beta_revoke", user.id, login=user.login)
    return user


def beta_holders(con: sqlite3.Connection) -> list[User]:
    """Аккаунты с выданной бетой, по логину."""
    rows = con.execute("SELECT * FROM users WHERE beta = 1 ORDER BY lower(login)").fetchall()
    return [u for u in map(_user, rows) if u is not None]
