"""After `npm run build`: exercise the real /status board with synthetic local-only HTTP responses."""
import asyncio
import mimetypes
import os
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


async def check(browser, width):
    page = await browser.new_page(viewport={"width": width, "height": 850}, service_workers="block")
    now = datetime.now(timezone.utc)
    ts, day = int(now.timestamp() * 1000), now.date().isoformat()
    good = {"state": "ok", "checked_at": ts, "infra": [{"id": name, "state": "ok"} for name in ("api", "bot")],
            "platforms": [{"id": "genius", "state": "degraded", "ms": None}]}
    state = {"current": good, "history": {"days": [], "incidents": []}}
    started, release = asyncio.Event(), asyncio.Event()
    delayed, errors = False, []
    page.on("pageerror", lambda e: errors.append(str(e)))

    async def serve(route):
        nonlocal delayed
        u = urlparse(route.request.url)
        if u.hostname != "sonar.test":
            return await route.abort()
        if u.path == "/api/status":
            value = state["current"]
            if delayed:
                delayed = False
                started.set()
                await release.wait()
            return await route.fulfill(status=503 if value is None else 200, json=value or {})
        if u.path == "/api/status/history":
            value = state["history"]
            return await route.fulfill(status=503 if value is None else 200, json=value or {})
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
        await page.goto("https://sonar.test/status/")
        await expect(banner).to_have_attribute("data-state", "ok")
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
        # A recently returned response may contain an old observation.
        state["current"] = {**good, "checked_at": ts - 20 * 60_000}
        await poll()
        await expect(banner).to_have_attribute("data-state", "none")
        # Pause an older request; its late green must not overwrite the newer down.
        state["current"] = good
        delayed = True
        await poll()
        await asyncio.wait_for(started.wait(), 3)
        state["current"] = {**good, "state": "down", "infra": [{"id": "api", "state": "down"}]}
        await poll()
        await expect(banner).to_have_attribute("data-state", "down")
        async with page.expect_response(lambda r: r.url.endswith("/api/status")) as old:
            release.set()
        await (await old.value).body()
        await page.evaluate("new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))")
        await expect(banner).to_have_attribute("data-state", "down")
        assert not errors, errors
    finally:
        release.set()
        await page.close()


async def main():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
        for width in (390, 1280):
            await check(browser, width)
        await browser.close()
    print("PASS: real status board at 390 / 1280 px; no samples, independent failures, recovery, stale and late snapshots.")


if __name__ == "__main__":
    asyncio.run(main())
