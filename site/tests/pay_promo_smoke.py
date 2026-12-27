"""Offline payment UI smoke against built Astro files. No provider or production network.
Run after npm run build: SONAR_CHROMIUM=/usr/bin/chromium python tests/pay_promo_smoke.py
"""
import asyncio
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse
from uuid import UUID

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


async def test_checkout():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for width in (375, 1240, 1920):
            context = await browser.new_context(viewport={"width": width, "height": 900}, reduced_motion="reduce")
            await context.add_cookies([{"name": "sonar_who", "value": "bob", "url": "https://sonar.test"}])
            page = await context.new_page()
            errors, creates, quotes = [], [], []
            state = {"enabled": True, "session": True, "price": 125, "reject": False, "recovery": None}
            old_quote = asyncio.Event()
            received = asyncio.Event()
            disconnect = asyncio.Event()
            page.on("pageerror", lambda e: errors.append(str(e)))

            async def serve(route):
                u = urlparse(route.request.url)
                if u.hostname != "sonar.test":
                    return await route.abort()
                if u.path == "/api/config":
                    return await route.fulfill(json={"promotions_enabled": state["enabled"],
                        "payments": {"enabled": True, "methods": [{"id": 2, "key": "sbp"}, {"id": 13, "key": "crypto"}]}})
                if u.path == "/api/web/me":
                    return await route.fulfill(status=200 if state["session"] else 401,
                        json={"user": {"username": "bob"}} if state["session"] else {})
                if u.path == "/api/web/pay/promo/quote":
                    body = route.request.post_data_json
                    quotes.append(body)
                    assert body["username"] == "bob"
                    if not state["session"]:
                        return await route.fulfill(status=401, json={"error":{"code":"auth_required"}})
                    if body["promo_code"] == "OLD":
                        await old_quote.wait()
                        amount = 100
                    else:
                        amount = state["price"]
                    quote = {"list_amount": 150, "amount": amount, "discount": 150 - amount, "currency": "RUB"}
                    if state["recovery"]:
                        quote["request_id"] = state["recovery"]
                    return await route.fulfill(json=quote)
                if u.path.startswith("/api/pay/orders/p_"):
                    return await route.fulfill(status=200 if state["session"] else 404,
                        json={"id": u.path.split("/")[-1], "status": "paid", "username": "bob", "deep_until": 4102444800000} if state["session"] else {})
                if u.path in ("/api/web/pay/promo/orders", "/api/pay/orders"):
                    body = route.request.post_data_json
                    creates.append((u.path, body))
                    if u.path == "/api/pay/orders" and body["username"] == "alice":
                        if not received.is_set():
                            received.set()
                            await disconnect.wait()
                            return await route.abort("connectionreset")
                        return await route.fulfill(status=409, json={"error": {"code": "checkout_exists"}})
                    if u.path.endswith("promo/orders"):
                        assert body["agree"] is True
                        UUID(body["request_id"])
                        if not state["session"]:
                            return await route.fulfill(status=401, json={"error":{"code":"auth_required"}})
                        if state["reject"]:
                            return await route.fulfill(status=409, json={"error":{"code":"promo_pending"}})
                        if body["expected_amount"] != state["price"]:
                            return await route.fulfill(status=409, json={"error":{"code":"promo_price_changed"}})
                    return await route.fulfill(status=503, json={"error":{"code":"generic"}})
                f = (DIST / u.path.lstrip("/")).resolve()
                if f.is_dir():
                    f = f / "index.html"
                if DIST not in f.parents or not f.is_file():
                    return await route.fulfill(status=404, body="")
                return await route.fulfill(path=f, content_type=mimetypes.guess_type(str(f))[0] or "application/octet-stream")

            await page.route("**/*", serve)
            await page.goto("https://sonar.test/en/pay/?plan=ping&period=1m")
            field = page.locator("[data-promo-input]")
            apply = page.locator("[data-promo-apply]")
            pay = page.locator("[data-pay-btn]")
            status = page.locator("[data-promo-status]")
            await expect(field).to_be_visible()
            await page.locator("[data-cookie-ok]").click()
            # Consent does not create an order. Quote preview is not a reservation.
            await page.locator("[data-agree]").check()
            # The cloud headless binary may omit synthetic insertion events.
            # Set the real DOM field and emit the same bubbling input event.
            async def fill_input(locator, value):
                await locator.evaluate("(el,value) => {el.value=value; el.dispatchEvent(new Event('input',{bubbles:true}));}",value)

            await fill_input(field, "OLD")
            async with page.expect_request("**/api/web/pay/promo/quote") as pending:
                await apply.click()
            assert (await pending.value).post_data_json["promo_code"] == "OLD"
            await expect(status).to_have_text("Checking promo code…")
            await fill_input(field, "NEW")
            async with page.expect_response("**/api/web/pay/promo/quote") as current:
                await apply.click()
            assert (await current.value).request.post_data_json["promo_code"] == "NEW"
            await expect(status).to_have_text("Promo code applied")
            assert not creates
            assert await page.locator("[data-sum-total]").all_text_contents() == ["125 ₽", "125 ₽"], await page.locator("[data-sum-total]").all_text_contents()
            await expect(page.locator("[data-review-total]")).to_have_text("125 ₽")
            old_quote.set()
            await page.wait_for_timeout(200)
            assert await page.locator("[data-sum-total]").all_text_contents() == ["125 ₽", "125 ₽"], await page.locator("[data-sum-total]").all_text_contents()
            await expect(page.locator("[data-review-total]")).to_have_text("125 ₽")
            assert "NEW" not in page.url and "OLD" not in page.url
            # Method change invalidates the displayed price and blocks checkout.
            await page.locator('[data-method="crypto"]').click()
            await expect(page.locator("[data-review-total]")).to_have_text("150 ₽")
            await expect(pay).to_be_disabled()
            await apply.click()
            await expect(status).to_have_text("Promo code applied")
            # Server price changes after preview: no silent full-price purchase.
            state["price"] = 130
            await pay.click()
            await expect(page.locator("[data-pay-error]")).to_contain_text("The price changed")
            await expect(pay).to_be_disabled()
            await apply.click()
            await expect(status).to_have_text("Promo code applied")
            await expect(page.locator("[data-review-total]")).to_have_text("130 ₽")
            assert await page.locator("[data-sum-total]").all_text_contents() == ["130 ₽", "130 ₽"], await page.locator("[data-sum-total]").all_text_contents()
            # Pending order discourages duplicate invoice; retries keep same request id.
            state["reject"] = True
            await pay.click()
            await expect(page.locator("[data-pay-error]")).to_contain_text("unfinished order")
            await expect(pay).to_be_enabled()
            await pay.click()
            await expect(page.locator("[data-pay-error]")).to_contain_text("unfinished order")
            assert creates[-1][1]["request_id"] == creates[-2][1]["request_id"]
            state["reject"] = False
            # 503 / ambiguous payment failure must keep the same confirmed quote and id.
            await pay.click()
            await expect(page.locator("[data-pay-error]")).not_to_have_attribute("hidden", "")
            await expect(pay).to_be_enabled()
            await pay.click()
            await expect(page.locator("[data-pay-error]")).not_to_have_attribute("hidden", "")
            assert creates[-1][1]["request_id"] == creates[-2][1]["request_id"]
            # Revoked authenticated session cannot make a promo purchase.
            state["session"] = False
            await pay.click()
            await expect(pay).to_be_disabled()
            await expect(page.locator("[data-pay-error]")).not_to_have_attribute("hidden", "")
            # Gift hides code, then ordinary purchase has no promo or price fields.
            await fill_input(page.locator("[data-user]"), "alice")
            await expect(field).not_to_be_visible()
            before = len(creates)
            await pay.evaluate("btn => {btn.click(); btn.dispatchEvent(new Event('click'))}")
            await asyncio.wait_for(received.wait(), timeout=5)
            await expect(pay).to_be_disabled()
            assert len(creates) == before + 1
            disconnect.set()
            await expect(page.locator("[data-pay-error]")).not_to_have_attribute("hidden", "")
            await pay.click()
            await expect(page.locator("[data-pay-error]")).to_contain_text("Order already submitted")
            route, body = creates[-1]
            UUID(body["checkout_id"])
            assert len(creates) == before + 2 and creates[-2][1] == body
            assert route == "/api/pay/orders" and body["username"] == "alice"
            assert not {"promo_code", "expected_amount", "request_id"}.intersection(body)
            await page.reload()
            # Способ оплаты в URL не сохраняется. Другая касса — отдельная попытка.
            await page.locator('[data-method="crypto"]').click()
            await page.locator("[data-agree]").check()
            await pay.click()
            await expect(page.locator("[data-pay-error]")).to_contain_text("Order already submitted")
            assert creates[-1][1] == body
            assert "alice" not in await page.evaluate("JSON.stringify(sessionStorage)")
            state["session"] = True
            recovered_id = "650556e5-ce44-4f90-b2d0-429c35657a99"
            state["recovery"] = recovered_id
            await page.goto("https://sonar.test/en/pay/?period=1m")
            await expect(field).to_be_visible()
            await fill_input(field, "NEW")
            await apply.click()
            await expect(status).to_have_text("Promo code applied")
            await page.locator("[data-agree]").check()
            await pay.click()
            await expect(page.locator("[data-pay-error]")).not_to_have_attribute("hidden", "")
            assert creates[-1][1]["request_id"] == recovered_id
            state["enabled"] = False
            await page.goto("https://sonar.test/en/pay/")
            await expect(page.locator("[data-pay-methods]")).to_be_visible()
            await expect(field).not_to_be_visible()
            state["session"] = False
            order = "p_abcdefghijklmnopqrstuv"
            await page.goto("https://sonar.test/en/pay/?order=" + order)
            await expect(page.locator("[data-pay-result]")).to_contain_text("Sign in to your Sonar account")
            assert "order=" + order in page.url
            state["session"] = True
            await page.reload()
            await expect(page.locator("[data-pay-result]")).to_contain_text("has Sonar Deep")
            assert not errors, errors
            await context.close()
            print(f"Offline checkout smoke passed at {width}px", flush=True)
        await browser.close()


if __name__ == "__main__":
    asyncio.run(test_checkout())
