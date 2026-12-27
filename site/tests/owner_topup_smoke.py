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
            username = "owner"
            mode = "new"
            state = {"enabled": True, "order_id": None, "status": None, "amount": None, "balance": 0, "can_start": True}
            gate = asyncio.Event()
            logout_entered, logout_release = asyncio.Event(), asyncio.Event()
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
                if u.path == "/api/web/logout":
                    logout_entered.set()
                    await logout_release.wait()
                    return await route.fulfill(status=503 if mode == "logout_failed" else 200, json={})
                if u.path in ("/api/web/me", "/api/web/profile"):
                    return await route.fulfill(json={"user": {"username": username}})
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
            state.update(status="partial_review")
            await recheck.click()
            await expect(card.locator("[data-topup-status]")).to_contain_text("partial" if prefix else "Частичный")
            assert "10" not in await card.locator("[data-topup-status]").inner_text()
            plan = page.locator("[data-plan-line]").first
            await expect(plan).not_to_have_text("")
            initial_plan = await plan.text_content()
            label = card.locator("[data-topup-status]")
            for status, balance in [("pending", 0), ("failed", 0), ("mismatch", 0),
                                    ("paid", 73), ("refunded", 0), ("canceled", 0)]:
                previous = await label.text_content()
                state.update(status=status, balance=balance)
                await recheck.click()
                await expect(label).not_to_have_text(previous)
                await expect(label).not_to_have_text("")
                await expect(card.locator("[data-topup-balance]")).to_contain_text(str(balance))
                await expect(plan).to_have_text(initial_plan)
                await expect(start).to_be_hidden()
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
            mode = "new"
            state.update(order_id=None, status=None, amount=None, can_start=True)
            await page.goto(path)
            gate.clear()
            await amount.fill("79")
            async with page.expect_request(lambda r: r.method == "POST" and r.url.endswith("/test-topup")):
                await start.click()
            await page.locator("[data-logout]:visible").first.click()
            await asyncio.wait_for(logout_entered.wait(), 6)
            async with page.expect_response(lambda r: r.url.endswith("/test-topup")) as completed:
                gate.set()
            await (await completed.value).finished()
            await page.wait_for_timeout(250)
            logout_release.set()
            assert len(checkouts) == 1 and page.url == path, (checkouts, page.url)
            await expect(page.locator('[data-view="login"]')).to_be_visible()
            await expect(card).to_be_hidden()
            username, mode = "guest", "forbidden"
            await ctx.add_cookies([{"name": "sonar_who", "value": username, "url": "https://sonar.test"}])
            async with page.expect_response(lambda r: r.url.endswith("/test-topup") and r.status == 404):
                await page.goto(path)
            await expect(page.locator('[data-view="app"]')).to_be_visible()
            await expect(card).to_be_hidden()
            assert not (await card.locator("[data-topup-balance]").text_content()).strip()
            username, mode = "owner", "logout_failed"
            await ctx.add_cookies([{"name": "sonar_who", "value": username, "url": "https://sonar.test"}])
            await page.goto(path)
            await expect(start).to_be_visible()
            state.update(order_id="last", status="pending", amount=79, can_start=False)
            await page.locator("[data-logout]:visible").first.click()
            await expect(card.locator("[data-topup-order-amount]")).to_contain_text("79")
            await expect(start).to_be_hidden()
            assert len(posts) == 3 and len(checkouts) == 1
            assert not errors, errors
            await ctx.close()
        await browser.close()


if __name__ == "__main__":
    asyncio.run(run())
    print("Owner top-up: /account/ 375px + /en/account/ 1280px OK (intercepted)")
