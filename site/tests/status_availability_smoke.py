"""After `npm run build`: exercise the real /status board with synthetic local-only HTTP responses."""
import asyncio
import mimetypes
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


async def check(browser, width):
    page = await browser.new_page(viewport={"width": width, "height": 850}, service_workers="block")
    now = datetime(2026, 12, 31, 23, 50, tzinfo=timezone.utc)
    await page.clock.set_fixed_time(now)
    ts, day = int(now.timestamp() * 1000), now.date().isoformat()
    good = {"state": "ok", "checked_at": ts, "infra": [{"id": name, "state": "ok"} for name in ("api", "bot")],
            "platforms": [{"id": "genius", "state": "degraded", "ms": None}]}
    state = {"current": good, "history": {"days": [], "incidents": []}}
    state["me"] = 503
    started, release = asyncio.Event(), asyncio.Event()
    delayed, errors = False, []
    history_started, history_release = asyncio.Event(), asyncio.Event()
    delay_history = True
    connectivity_requests = []
    page.on("pageerror", lambda e: errors.append(str(e)))

    async def serve(route):
        nonlocal delayed, delay_history
        u = urlparse(route.request.url)
        if u.hostname != "sonar.test":
            if route.request.resource_type in ("xhr", "fetch"):
                connectivity_requests.append(u.hostname)
            return await route.abort()
        if u.path == "/api/status":
            value = state["current"]
            if delayed:
                delayed = False
                started.set()
                await release.wait()
            if value == "transport":
                return await route.abort("connectionrefused")
            if value == "malformed":
                return await route.fulfill(status=200, content_type="application/json", body="bad JSON")
            return await route.fulfill(status=503 if value is None else 200, json=value or {})
        if u.path == "/api/status/history":
            value = state["history"]
            if delay_history:
                delay_history = False
                history_started.set()
                await history_release.wait()
            return await route.fulfill(status=503 if value is None else 200, json=value or {})
        if u.path == "/api/web/me":
            if state["me"] == "transport":
                return await route.abort("connectionrefused")
            return await route.fulfill(status=state["me"], json={})
        if u.path.startswith("/api/"):
            return await route.fulfill(status=404, json={})
        target = (DIST / u.path.lstrip("/")).resolve()
        if target.is_dir():
            target /= "index.html"
        if DIST not in target.parents or not target.is_file():
            return await route.fulfill(status=404, body="")
        await route.fulfill(path=target, content_type=mimetypes.guess_type(target)[0] or "application/octet-stream")

    async def poll():
        await page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")

    await page.route("**/*", serve)
    banner = page.locator("[data-banner]")
    api = page.locator("[data-row=api]")
    genius = page.locator("[data-row=genius]")
    legend = page.locator("[data-status-legend]")
    incidents = page.locator("[data-incidents-text]")
    try:
        # Держим историю открытой. Уже полученный статус должен отобразиться сразу.
        await page.goto("https://sonar.test/status/")
        await asyncio.wait_for(history_started.wait(), 10)
        await expect(banner).to_have_attribute("data-state", "ok", timeout=3000)
        history_release.set()
        await expect(page.locator("[data-row=storage]")).to_have_count(0)
        await expect(genius).to_have_attribute("data-state", "degraded")
        await expect(genius.locator("[data-bars]")).to_be_hidden()
        await expect(legend).to_be_hidden()
        await expect(incidents).to_have_text("Нет данных")
        # No history is not a current outage; no current snapshot isn't a historical outage either.
        state["history"] = None
        await poll()
        await expect(banner).to_have_attribute("data-state", "ok")
        state["history"] = {"days": [{"date": day, "items": {"api": 100}}], "incidents": []}
        state["current"] = None
        await poll()
        await expect(banner).to_have_attribute("data-state", "error")
        await expect(api).to_have_attribute("data-state", "none")
        await expect(api.locator("[data-bars]")).to_be_visible()
        await expect(legend).to_be_visible()
        await expect(genius.locator("..").locator("..")).to_be_hidden()
        detail = page.locator("[data-banner-text]")
        await expect(detail).to_have_text("Сервер ответил ошибкой. Попробуй позже.")
        for failure, message in (("transport", "другую сеть или VPN"), ("malformed", "Не удалось прочитать ответ")):
            state["current"] = failure
            await poll()
            await expect(detail).to_contain_text(message)
        # A recently returned response may contain an old observation.
        state["current"] = {**good, "checked_at": ts - 20 * 60_000}
        await poll()
        await expect(banner).to_have_attribute("data-state", "none")
        # Pause an older request; its late green must not overwrite the newer down.
        state["current"] = good
        # Обратный порядок. История обновляется даже до ответа текущего статуса.
        state["history"] = {"days": [{"date": day, "items": {"api": 0}}], "incidents": []}
        delayed = True
        await poll()
        await asyncio.wait_for(started.wait(), 3)
        await expect(api.locator(".bar").last).to_have_attribute("data-state", "down", timeout=3000)
        state["current"] = {**good, "state": "down", "infra": [{"id": "api", "state": "down"}]}
        await poll()
        await expect(banner).to_have_attribute("data-state", "down")
        async with page.expect_response(lambda r: r.url.endswith("/api/status")) as old:
            release.set()
        await (await old.value).body()
        await page.evaluate("new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))")
        await expect(banner).to_have_attribute("data-state", "down")
        # После смены дня кэш может ещё содержать первый день прошлого окна.
        # Его данные не должны создавать пустой график и ложный процент аптайма.
        expired = (now.date() - timedelta(days=30)).isoformat()
        state["current"] = good
        state["history"] = {"days": [{"date": expired, "items": {"api": 0, "apple": 100}}]}
        await poll()
        await expect(banner).to_have_attribute("data-state", "ok")
        await expect(api.locator("[data-bars]")).to_be_hidden()
        await expect(legend).to_be_hidden()
        await expect(page.locator("[data-row=apple]")).to_be_hidden()
        await expect(incidents).to_have_text("Нет данных")
        # Ушли на 16 минут и вернулись после полуночи UTC. Пока оба запроса висят,
        # прошлый статус уже устарел, а измерение за вчера остаётся во вчерашней колонке.
        state["history"] = {"days": [{"date": day, "items": {"api": 100}}]}
        await poll()
        bars = api.locator(".bar")
        await expect(bars.last).to_have_attribute("data-state", "ok")
        later = now + timedelta(minutes=16)
        await page.clock.set_fixed_time(later)
        started.clear()
        release.clear()
        history_started.clear()
        history_release.clear()
        delayed = delay_history = True
        state["current"] = {**good, "checked_at": int(later.timestamp() * 1000)}
        await poll()
        await asyncio.wait_for(asyncio.gather(started.wait(), history_started.wait()), 3)
        await expect(banner).to_have_attribute("data-state", "none", timeout=2000)
        await expect(bars.last).to_have_attribute("data-date", later.date().isoformat())
        await expect(bars.last).to_have_attribute("data-state", "none")
        await expect(bars.nth(-2)).to_have_attribute("data-state", "ok")
        release.set()
        await expect(banner).to_have_attribute("data-state", "ok", timeout=2000)
        history_release.set()
        # На узком экране уведомление закрывает кнопку повторной попытки в кабинете.
        await page.locator("[data-cookie-ok]").click()
        await page.goto("https://sonar.test/account/")
        message = page.locator("[data-boot-message]")
        await expect(message).to_have_text("Сервер ответил ошибкой. Попробуй позже.")
        for code, text in (("transport", "другую сеть или VPN"), (200, "Не удалось прочитать ответ")):
            state["me"] = code
            await page.locator("[data-boot-retry]").click()
            await expect(message).to_contain_text(text)
        state["me"] = 401
        await page.locator("[data-boot-retry]").click()
        await expect(page.locator("[data-view=login]")).to_be_visible()
        await expect(message).to_be_hidden()
        assert not errors, errors
        assert connectivity_requests == [], connectivity_requests  # manual comparison must not make a third-party probe
    finally:
        release.set()
        history_release.set()
        await page.close()


async def check_server_diag(browser):
    """The actual self-contained server page; never probe a real service or log a user address."""
    page = await browser.new_page(service_workers="block")
    mode = "transport"
    connectivity_requests = []

    async def serve(route):
        u = urlparse(route.request.url)
        if u.hostname != "sonar.test":
            if route.request.resource_type in ("xhr", "fetch"):
                connectivity_requests.append(u.hostname)
            return await route.abort()
        if u.path == "/diag":
            return await route.fulfill(path=DIST.parents[1] / "server/sonar/diag_page.html", content_type="text/html")
        if u.path == "/api/diag":
            return await route.fulfill(json={})
        if u.path == "/api/diag/payload":
            if mode == "transport":
                return await route.abort("connectionrefused")
            if mode == "http":
                return await route.fulfill(status=503, body="")
            kb = int(parse_qs(u.query)["kb"][0])
            return await route.fulfill(body=bytes(kb * 1024))
        return await route.fulfill(status=404)

    await page.route("**/*", serve)
    try:
        await page.goto("https://sonar.test/diag")
        summary = page.locator("#summary")
        for mode, expected in (("transport", "другую сеть или VPN"), ("http", "HTTP 503"), ("ok", "Всё дошло: 30 из 30")):
            await page.get_by_role("button", name="Проверить").click()
            await expect(summary).to_contain_text(expected)
            if mode == "transport":
                await expect(summary).to_contain_text("Google")
                await expect(summary).to_contain_text("для .ru")
            else:
                await expect(summary).not_to_contain_text("VPN")
        assert connectivity_requests == [], connectivity_requests
    finally:
        await page.close()


async def main():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
        for width in (390, 1280):
            await check(browser, width)
        await check_server_diag(browser)
        await browser.close()
    print("PASS: /status and /account network, HTTP, invalid data and recovery at 390 / 1280 px; /diag network, HTTP and success.")


if __name__ == "__main__":
    asyncio.run(main())
