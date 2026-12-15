"""IndexNow после обновления сайта: адреса из sitemap, тело запроса, не чаще раза в час, ошибка не ломает обновление.
Живых запросов нет: «Bing» — локальный aiohttp-сервер."""
import asyncio
import logging

import pytest
from aiohttp import web
from aiohttp.test_utils import TestServer

from sonar import indexnow, updater as U
from sonar.db import kv_get, kv_set

SITEMAP = """<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9" xmlns:xhtml="http://www.w3.org/1999/xhtml">
<url><loc>https://try-sonar.ru/</loc><xhtml:link rel="alternate" hreflang="en" href="https://try-sonar.ru/en/"/></url>
<url><loc>https://try-sonar.ru/en/</loc></url>
<url><loc>https://try-sonar.ru/faq/</loc></url>
<url><loc>https://try-sonar.ru/faq/</loc></url>
<url><loc>https://try-sonar.ru/account/</loc></url>
<url><loc>https://try-sonar.ru/en/pay/</loc></url>
<url><loc>https://try-sonar.ru/subscription</loc></url>
<url><loc>https://try-sonar.ru/p/</loc></url>
<url><loc>https://try-sonar.ru/uk/t/</loc></url>
<url><loc>https://try-sonar.ru/404.html</loc></url>
<url><loc>https://evil.example/x</loc></url>
</urlset>
"""
# закрыты только noindex-страницы (account, p, t, 404); pay и subscription открыты и есть в sitemap
OPEN = ["https://try-sonar.ru/", "https://try-sonar.ru/en/", "https://try-sonar.ru/faq/",
        "https://try-sonar.ru/en/pay/", "https://try-sonar.ru/subscription"]


@pytest.fixture
def site(tmp_path):
    d = tmp_path / "site"
    d.mkdir()
    (d / "sitemap.xml").write_text(SITEMAP, encoding="utf-8")
    return d


@pytest.fixture
def hosted(monkeypatch):
    monkeypatch.setenv("SONAR_HOME", "/tmp/sonar-home-test")


def run_ping(site, con, answer):
    """answer — код ответа «Bing» или None (соединения нет). Возвращает (итог, принятые тела)."""
    got = []

    async def handler(request):
        got.append(await request.json())
        return web.Response(status=answer)

    async def go():
        app = web.Application()
        app.router.add_post("/indexnow", handler)
        server = TestServer(app)
        await server.start_server()
        url = str(server.make_url("/indexnow"))
        if answer is None:
            await server.close()
        try:
            return await indexnow.ping(site, con, endpoint=url)
        finally:
            if answer is not None:
                await server.close()

    return asyncio.run(go()), got


def test_urls_from_sitemap_filters(site):
    assert indexnow.urls_from_sitemap(site) == OPEN


def test_urls_from_sitemap_index(site):
    (site / "sitemap.xml").write_text(
        '<sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'
        "<sitemap><loc>https://try-sonar.ru/sitemap-0.xml</loc></sitemap></sitemapindex>", encoding="utf-8")
    (site / "sitemap-0.xml").write_text(SITEMAP, encoding="utf-8")
    assert indexnow.urls_from_sitemap(site) == OPEN


def test_urls_limit_and_broken(site, monkeypatch):
    monkeypatch.setattr(indexnow, "MAX_URLS", 2)
    assert indexnow.urls_from_sitemap(site) == OPEN[:2]
    (site / "sitemap.xml").write_text("<urlset", encoding="utf-8")
    assert indexnow.urls_from_sitemap(site) == []


def test_sent(site, con, hosted):
    result, got = run_ping(site, con, 200)
    assert result == "sent"
    assert got == [{"host": "try-sonar.ru", "key": indexnow.KEY,
                    "keyLocation": f"https://try-sonar.ru/{indexnow.KEY}.txt", "urlList": OPEN}]


def test_accepted_202(site, con, hosted):
    assert run_ping(site, con, 202)[0] == "sent"


def test_second_call_within_hour_is_skipped(site, con, hosted):
    assert run_ping(site, con, 200)[0] == "sent"
    result, got = run_ping(site, con, 200)
    assert (result, got) == ("skipped", [])


def test_network_error_failed_and_logged(site, con, hosted, caplog):
    with caplog.at_level(logging.WARNING, logger="sonar.indexnow"):
        result, _ = run_ping(site, con, None)
    assert result == "failed"
    assert "indexnow_failed" in caplog.text
    # метка стоит и после ошибки: следующая попытка раньше чем через час не пойдёт
    assert run_ping(site, con, 200)[0] == "skipped"


def test_error_code_failed_and_logged(site, con, hosted, caplog):
    with caplog.at_level(logging.WARNING, logger="sonar.indexnow"):
        result, _ = run_ping(site, con, 403)
    assert result == "failed"
    assert "indexnow_failed code=403" in caplog.text


def test_interval_passed_sends_again(site, con, hosted, monkeypatch):
    assert run_ping(site, con, 200)[0] == "sent"
    monkeypatch.setattr(indexnow, "MIN_INTERVAL_S", 0)
    assert run_ping(site, con, 200)[0] == "sent"


def run_start(site, con, answer):
    """Как run_ping, но через `ping_on_start`."""
    got = []

    async def handler(request):
        got.append(await request.json())
        return web.Response(status=answer)

    async def go():
        app = web.Application()
        app.router.add_post("/indexnow", handler)
        server = TestServer(app)
        await server.start_server()
        try:
            return await indexnow.ping_on_start(site, con, endpoint=str(server.make_url("/indexnow")))
        finally:
            await server.close()

    return asyncio.run(go()), got


def test_sent_saves_version(site, con, hosted):
    (site / ".version").write_text("v1\n")
    assert run_ping(site, con, 200)[0] == "sent"
    assert kv_get(con, indexnow.VERSION_KEY) == "v1"


def test_failed_does_not_save_version(site, con, hosted):
    (site / ".version").write_text("v1")
    assert run_ping(site, con, 403)[0] == "failed"
    assert kv_get(con, indexnow.VERSION_KEY) is None


def test_start_same_version_sends_nothing_and_keeps_hour_window(site, con, hosted):
    (site / ".version").write_text("v1")
    kv_set(con, indexnow.VERSION_KEY, "v1")
    assert run_start(site, con, 200) == ("none", [])
    assert kv_get(con, indexnow.LAST_KEY) is None


def test_start_new_version_sends_and_saves(site, con, hosted):
    (site / ".version").write_text("v2")
    kv_set(con, indexnow.VERSION_KEY, "v1")
    result, got = run_start(site, con, 200)
    assert result == "sent" and len(got) == 1
    assert kv_get(con, indexnow.VERSION_KEY) == "v2"
    assert run_start(site, con, 200) == ("none", [])      # повторный старт с той же версией


def test_start_without_version_file_sends_nothing(site, con, hosted):
    assert run_start(site, con, 200) == ("none", [])
    assert kv_get(con, indexnow.LAST_KEY) is None


def test_start_new_version_failed_keeps_old_version(site, con, hosted):
    (site / ".version").write_text("v2")
    kv_set(con, indexnow.VERSION_KEY, "v1")
    assert run_start(site, con, 500)[0] == "failed"
    assert kv_get(con, indexnow.VERSION_KEY) == "v1"


def test_skipped_logged(site, con, hosted, caplog):
    assert run_ping(site, con, 200)[0] == "sent"
    with caplog.at_level(logging.INFO, logger="sonar.indexnow"):
        assert run_ping(site, con, 200)[0] == "skipped"
    assert "indexnow: skipped" in caplog.text


def test_none_without_home_or_sitemap(site, con, tmp_path, monkeypatch):
    monkeypatch.delenv("SONAR_HOME", raising=False)
    assert run_ping(site, con, 200) == ("none", [])
    monkeypatch.setenv("SONAR_HOME", "/tmp/sonar-home-test")
    assert run_ping(tmp_path / "no-site", con, 200) == ("none", [])
    (site / "sitemap.xml").unlink()
    assert run_ping(site, con, 200) == ("none", [])


def test_update_site_runs_ping_in_background_and_survives_errors(tmp_path):
    calls = []

    class Fake(U.Updater):
        def _module(self):
            class M:
                @staticmethod
                def update_site():
                    return state
            return M

    async def hook():
        calls.append(1)
        raise RuntimeError("пинг упал")

    async def go():
        up = Fake(tmp_path)
        up.on_site_updated = hook
        assert await up.update_site() == "updated"
        await asyncio.gather(*up._background)
        assert calls == [1]

    state = "updated"
    asyncio.run(go())

    state = "same"

    async def go_same():
        up = Fake(tmp_path)
        up.on_site_updated = hook
        assert await up.update_site() == "same"
        assert not up._background
    asyncio.run(go_same())
    assert len(calls) == 1
