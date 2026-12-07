"""Проверка подписи Cloudflare Access (заголовок `Cf-Access-Jwt-Assertion`) на хосте админки.

Без неё Access обходится запросом прямо на IP хостинга с нужным Host. Сам токен нигде не пишем: ни в журнал, ни в
текст ошибок — только причину (класс исключения)."""
from __future__ import annotations

import asyncio
import logging
from typing import Any, Callable

import jwt
from jwt import PyJWKClient

log = logging.getLogger("sonar.admin.access")

HEADER = b"cf-access-jwt-assertion"
JWKS_LIFESPAN_S = 3600
SUFFIX = ".cloudflareaccess.com"


def normalize_team(raw: str) -> str:
    """`sonar`, `sonar.cloudflareaccess.com` и `https://sonar.cloudflareaccess.com/` — один и тот же домен команды."""
    team = raw.strip().lower().removeprefix("https://").removeprefix("http://").split("/")[0].split(":")[0]
    if team and "." not in team:
        team += SUFFIX
    return team


class AccessVerifier:
    """Проверяет JWT Cloudflare Access: подпись по ключам команды, aud приложения, издатель и срок.

    `key_getter(token) -> ключ` подменяется в тестах (без сети); по умолчанию ключи берёт `PyJWKClient`
    с кэшем на час."""

    def __init__(self, team: str, aud: str, key_getter: Callable[[str], Any] | None = None) -> None:
        self.team, self.aud = normalize_team(team), aud.strip()
        self.issuer = f"https://{self.team}"
        if key_getter is None:
            client = PyJWKClient(f"{self.issuer}/cdn-cgi/access/certs", cache_keys=True, lifespan=JWKS_LIFESPAN_S)
            key_getter = lambda token: client.get_signing_key_from_jwt(token).key  # noqa: E731
        self._key_getter = key_getter

    def _check(self, token: str) -> None:
        key = self._key_getter(token)   # синхронная сеть (ключи команды) — вызывается из потока
        jwt.decode(token, key, algorithms=["RS256"], audience=self.aud, issuer=self.issuer,
                   options={"require": ["exp", "aud", "iss"]})

    async def verify(self, token: str | None) -> bool:
        if not token:
            return False
        try:
            await asyncio.to_thread(self._check, token)
        except Exception as exc:   # подпись, aud, exp, сеть — любая ошибка = не пускаем; токен в журнал не пишем
            log.warning("Cloudflare Access: токен не принят (%s)", type(exc).__name__)
            return False
        return True
