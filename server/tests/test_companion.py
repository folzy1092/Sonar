from starlette.applications import Starlette
from starlette.routing import Route
from starlette.responses import Response
from starlette.testclient import TestClient
from sonar.companion import Companion, IN_HEADERS, OUT_HEADERS


def test_routes_fail_closed(tmp_path):
    async def sonar(request):
        return Response("sonar")

    app = Companion(Starlette(routes=[Route("/{path:path}", sonar)]), tmp_path)
    with TestClient(app, base_url="https://try-sonar.ru") as c:
        for path in ["/", "/api/status", "/slavahq2", "/admin"]:
            assert c.get(path).text == "sonar"
        for path in [
            "/slavahq",
            "/slavahq/health",
            "/.well-known/oauth-protected-resource/slavahq/mcp",
        ]:
            assert c.get(path).status_code == 503
        assert (
            c.get("/slavahq/", headers={"host": "untrusted.invalid"}).status_code == 404
        )
    assert "cookie" not in IN_HEADERS
    assert "set-cookie" not in OUT_HEADERS
    assert "x-hub-signature-256" in IN_HEADERS


def test_unix_proxy_filters_cookies(tmp_path):
    import asyncio
    import socket
    import pytest
    from aiohttp import web
    from starlette.requests import Request

    if not hasattr(socket, "AF_UNIX"):
        pytest.skip("Unix sockets required")

    async def run():
        async def handler(request):
            assert not request.cookies
            assert request.headers["Authorization"] == "Bearer fixture"
            assert request.headers["Mcp-Method"] == "tools/call"
            assert request.headers["Mcp-Name"] == "slavahq_overview"
            assert await request.read() == b"fixture"
            return web.Response(text="ok", headers={"Set-Cookie": "bad=1"})

        app = web.Application()
        app.router.add_post("/slavahq/test", handler)
        runner = web.AppRunner(app)
        await runner.setup()
        proxy = Companion(None, tmp_path)
        await web.UnixSite(runner, str(proxy.sock)).start()

        async def receive():
            return {"type": "http.request", "body": b"fixture"}

        try:
            request = Request(
                {
                    "type": "http",
                    "headers": [
                        (b"authorization", b"Bearer fixture"),
                        (b"mcp-method", b"tools/call"),
                        (b"mcp-name", b"slavahq_overview"),
                        (b"cookie", b"bad=1"),
                    ],
                    "method": "POST",
                    "query_string": b"",
                },
                receive,
            )
            result = await proxy.forward(request, "/slavahq/test")
            assert result.body == b"ok" and "set-cookie" not in result.headers
        finally:
            await runner.cleanup()

    asyncio.run(run())
