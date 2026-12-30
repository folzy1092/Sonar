"""Optional SlavaHQ service. Only a fixed prefix can reach its private Unix socket."""

import asyncio
import hashlib
import logging
import os
import re
import secrets
import sys
import time
from contextlib import asynccontextmanager
from pathlib import Path

import aiohttp
from starlette.requests import Request
from starlette.responses import Response

log = logging.getLogger(__name__)
BASE = "/slavahq"
REMEMBER = BASE + "/bridge/remember"
COOKIE = "__Secure-SlavaHQ"


def issue_hq_link():
    home = os.getenv("SONAR_HOME")
    if not home:
        return None
    directory = Path(home) / "slavahq"
    if not (directory / "enabled").is_file() or not (directory / "state").is_dir():
        return None
    ticket = secrets.token_urlsafe(32)
    digest = hashlib.sha256(ticket.encode("ascii")).hexdigest()
    target = directory / "state" / "tg-login"
    tmp = target.with_suffix("." + secrets.token_hex(8))
    with os.fdopen(os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
        stream.write(f"{time.time()+300} {digest}")
    tmp.replace(target)
    return "https://try-sonar.ru/slavahq/#tg=" + ticket


def remember_headers(request, path, headers):
    if path == REMEMBER and request.method == "POST":
        value = request.cookies.get(COOKIE, "")
        if re.fullmatch(r"[a-zA-Z0-9_-]{43}", value):
            headers["Cookie"] = f"{COOKIE}={value}"


def set_remember(response, path, value):
    if path == REMEMBER and response.status_code == 200 and value:
        if value == "clear" or re.fullmatch(r"[a-zA-Z0-9_-]{43}", value):
            response.set_cookie(COOKIE, "" if value == "clear" else value,
                                max_age=0 if value == "clear" else 31536000,
                                path=REMEMBER, secure=True, httponly=True, samesite="strict")

DISCOVERY = {
    "/.well-known/oauth-authorization-server/slavahq",
    "/.well-known/oauth-protected-resource/slavahq/mcp",
}
IN_HEADERS = {
    "accept",
    "content-type",
    "authorization",
    "origin",
    "x-slava",
    "if-match",
    "if-none-match",
    "mcp-protocol-version",
    "mcp-method",
    "mcp-name",
    "x-github-delivery",
    "x-github-event",
    "x-hub-signature-256",
    "sec-fetch-site",
}
OUT_HEADERS = {
    "mcp-protocol-version",
    "content-type",
    "content-security-policy",
    "location",
    "www-authenticate",
    "etag",
    "allow",
    "access-control-allow-origin",
    "access-control-allow-headers",
    "access-control-allow-methods",
    "content-disposition",
    "mcp-protocol-version",
}


class Companion:
    def __init__(self, app, directory):
        self.app, self.directory = app, directory
        self.sock = directory / "service.sock"

    async def __call__(self, scope, receive, send):
        path = scope.get("path", "")
        if scope["type"] != "http" or not (
            path == BASE or path.startswith(BASE + "/") or path in DISCOVERY
        ):
            return await self.app(scope, receive, send)
        request = Request(scope, receive)
        if request.headers.get("host", "").lower() not in (
            "try-sonar.ru",
            "try-sonar.ru:443",
        ):
            return await Response(status_code=404)(scope, receive, send)
        try:
            response = await self.forward(request, path)
        except Exception:
            # No payloads, query strings, signed URLs or credentials in Sonar logs.
            response = Response(status_code=503)
        await response(scope, receive, send)

    async def forward(self, request, path):
        if request.method not in {"GET", "HEAD", "POST", "PUT", "PATCH", "OPTIONS"}:
            return Response(status_code=405)
        if not self.sock.is_socket():
            return Response(status_code=503)
        if any(s in (".", "..") for s in path.split("/")) or any(
            c in path for c in "?#\\%"
        ):
            return Response(status_code=400)
        url = "http://localhost" + path
        if query := request.scope["query_string"]:
            url += "?" + query.decode("ascii")
        body = bytearray()
        limit = 2097152 if path == BASE + "/api/v1/hooks/github" else 65536
        async for part in request.stream():
            if len(body) + len(part) > limit:
                return Response(status_code=413)
            body.extend(part)
        for field in ("mcp-method", "mcp-name", "mcp-protocol-version"):
            if len(request.headers.getlist(field)) > 1:
                return Response(status_code=400)
        headers = {k: v for k, v in request.headers.items() if k.lower() in IN_HEADERS}
        remember_headers(request, path, headers)
        headers["Host"] = "try-sonar.ru"
        async with aiohttp.ClientSession(
            connector=aiohttp.UnixConnector(path=str(self.sock)),
            timeout=aiohttp.ClientTimeout(total=35),
        ) as client:
            async with client.request(
                request.method,
                url,
                data=bytes(body),
                headers=headers,
                allow_redirects=False,
            ) as upstream:
                data = await upstream.read()
                result = {
                    k: v
                    for k, v in upstream.headers.items()
                    if k.lower() in OUT_HEADERS
                }
                result.update(
                    {
                        "Cache-Control": "no-store",
                        "X-Content-Type-Options": "nosniff",
                        "Referrer-Policy": "no-referrer",
                        "X-Robots-Tag": "noindex, nofollow",
                    }
                )
                response = Response(data, status_code=upstream.status, headers=result)
                set_remember(response, path, upstream.headers.get("X-HQ-Remember"))
                return response


async def _supervise(directory):
    while (directory / "enabled").is_file():
        process = None
        try:
            process = await asyncio.create_subprocess_exec(
                sys.executable,
                "-I",
                str(directory / "launch.py"),
                cwd=directory,
                stdin=asyncio.subprocess.DEVNULL,
                env={
                    "PATH": os.defpath,
                    "HOME": str(directory),
                    "LANG": "C.UTF-8",
                    "MALLOC_ARENA_MAX": "2",
                },
            )
            await process.wait()
        except OSError:
            log.warning("SlavaHQ startup unavailable")
        finally:
            if process and process.returncode is None:
                try:
                    process.terminate()
                    await asyncio.wait_for(process.wait(), 4)
                except asyncio.TimeoutError:
                    process.kill()
                    await process.wait()
                except ProcessLookupError:
                    pass
        await asyncio.sleep(15)


@asynccontextmanager
async def companion(app):
    home = os.getenv("SONAR_HOME")
    directory = Path(home) / "slavahq" if home else None
    if (
        not directory
        or not (directory / "enabled").is_file()
        or sys.platform != "linux"
    ):
        yield app
        return
    task = asyncio.create_task(_supervise(directory))
    try:
        yield Companion(app, directory)
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
