"""Owner top-up from the built /account/ page. All requests intercepted; no real checkout.
Run: npm run build && SONAR_CHROMIUM=/usr/bin/chromium python tests/owner_topup_smoke.py
"""
import asyncio
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


async def run():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for prefix, width in [("", 375), ("en/", 1280)]:
            ctx = await browser.new_context(viewport={"width": width, "height": 850}, reduced_motion="reduce",
                                            service_workers="block")
            page = await ctx.new_page()
            await ctx.add_cookies([{"name": "sonar_who", "value": "owner", "url": "https://sonar.test"}])
            path = f"https://sonar.test/{prefix}account/"
            checkout = "https://checkout.test/fixture-only"
            posts, checkouts, errors = [], [], []
            mode = "new"
            state = {"enabled": True, "order_id": None, "status": None, "amount": None, "balance": 0, "can_start": True}
            gate = asyncio.Event()
            page.on("pageerror", lambda e: errors.append(str(e)))

            async def serve(route):
                u = urlparse(route.request.url)
                if route.request.url == checkout:
                    checkouts.append(True)
                    return await route.fulfill(content_type="text/html", body="<p>Mock checkout</p>")
                if u.hostname != "sonar.test":
                    return await route.abort()
                if u.path == "/api/web/profile/test-topup":
                    if route.request.method == "POST":
                        assert route.request.headers.get("content-type") == "application/json"
                        posts.append(route.request.post_data_json)
                        await gate.wait()
                        return await route.fulfill(json={"url": checkout, **({"amount": posts[-1]["amount"]}
                            if mode != "legacy" else {})})
                    return await route.fulfill(status=404 if mode == "forbidden" else 200, json=state)
                if u.path in ("/api/web/me", "/api/web/profile"):
                    return await route.fulfill(json={"user": {"username": "owner"}})
                if u.path.startswith("/api/"):
                    return await route.fulfill(json={})
                f = (DIST / u.path.lstrip("/")).resolve()
                if f.is_dir():
                    f = f / "index.html"
                if DIST not in f.parents or not f.is_file():
                    return await route.fulfill(status=404)
                return await route.fulfill(path=f, content_type=mimetypes.guess_type(str(f))[0] or "application/octet-stream")

            await ctx.route("**/*", serve)
            await page.goto(path)
            card = page.locator("[data-owner-topup]")
            amount, start = card.locator("[data-topup-amount]"), card.locator("[data-topup-start]")
            recheck = card.locator("[data-topup-recheck]")
            error = card.locator("[data-topup-error]")
            await expect(amount).to_have_value("10")
            await expect(amount).to_be_visible()
            for invalid in ("9", "10.10", "1e2", "1001", ""):
                await amount.fill(invalid)
                await amount.press("Enter")
                await expect(error).to_be_visible()
                await expect(amount).to_be_focused()
            assert not posts
            await amount.fill("73")
            await start.click()
            await expect(start).to_be_disabled()
            await card.locator("form").evaluate("f => f.requestSubmit()")
            assert not checkouts
            gate.set()
            await page.wait_for_url(checkout)
            assert posts == [{"amount": 73}] and len(checkouts) == 1
            state.update(order_id="p_test", status="pending", amount=73, can_start=False)
            await page.goto(path)
            await expect(amount).to_be_hidden()
            await expect(recheck).to_be_visible()
            await expect(card.locator("[data-topup-order-amount]")).to_contain_text("73")
            strings = await card.locator("[data-topup-strings]").evaluate("el => JSON.parse(el.textContent)")
            status = card.locator("[data-topup-status]")
            balance = card.locator("[data-topup-balance]")
            for name, credited in (("mismatch", 0), ("failed", 0), ("canceled", 0), ("paid", 73),
                                   ("disputed", 0), ("refunded", 0), ("chargeback", 0)):
                state.update(status=name, balance=credited)
                await recheck.click()
                await expect(status).to_have_text(strings["statuses"][name])
                await expect(balance).to_have_text(f"{credited} ₽")
                await expect(start).to_be_hidden()
                assert posts == [{"amount": 73}] and len(checkouts) == 1
            state.update(status="partial_review")
            await recheck.click()
            await expect(card.locator("[data-topup-status]")).to_contain_text("partial" if prefix else "Частичный")
            assert "10" not in await card.locator("[data-topup-status]").inner_text()
            state.update(status="test_reviewed", can_start=True)
            await recheck.click()
            await expect(start).to_be_enabled()
            mode = "legacy"
            state.update(status="pending", can_start=False, amount=10)
            await amount.fill("123")
            await amount.press("Enter")
            await expect(error).to_contain_text("did not confirm" if prefix else "не подтвердила")
            await expect(start).to_be_hidden()
            await expect(card.locator("[data-topup-order-amount]")).to_contain_text("10")
            assert posts == [{"amount": 73}, {"amount": 123}] and len(checkouts) == 1
            mode = "forbidden"
            await recheck.click()
            await expect(card).to_be_hidden()
            assert not await balance.text_content()
            assert not await status.text_content()
            assert not await card.locator("[data-topup-order-amount]").text_content()
            assert not errors, errors
            await ctx.close()
        await browser.close()


if __name__ == "__main__":
    asyncio.run(run())
    print("Owner top-up: /account/ 375px + /en/account/ 1280px OK (intercepted)")
