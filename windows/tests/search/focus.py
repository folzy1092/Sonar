"""R7. Возврат по истории из карточки артиста с фокусом на исходной плитке."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5287").rstrip("/") + "/tests/search/preview.html?navigation"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--disable-gpu", "--no-proxy-server"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru", reduced_motion="reduce")
    errors = []
    page.on("pageerror", lambda err: (errors.append(str(err)), print(err)))
    page.route("https://**", lambda route: route.abort())
    page.goto(url, wait_until="domcontentloaded", timeout=60000)
    page.wait_for_function("!!window.fixture", timeout=60000)
    run = page.evaluate
    field = page.locator('input[type=text]')
    expect(field).to_be_focused()
    field.fill("onda andar")
    page.get_by_role("button", name="Артисты", exact=True).click()
    for n in [24, 35]:
        if page.locator(".tile").count() < n:
            page.get_by_role("button", name="Показать ещё", exact=True).press("Enter")
        expect(page.locator(f'.tile[title="Artist {n}"]')).to_have_count(1)
    artist = page.locator('.tile[title="Artist 24"]')
    artist.focus()
    artist.evaluate("el => el.scrollIntoView({block:'center'})")
    scroll = page.locator("div.scroll")
    top = scroll.evaluate("el => el.scrollTop")
    assert top > 0
    before = run("fixture.calls.length")
    page.keyboard.press("Enter")
    back = page.get_by_role("button", name="Назад", exact=True)
    expect(back).to_be_visible()
    assert run("fixture.router.key") == "artist:sca:24"
    back.press("Enter")
    expect(field).to_have_value("onda andar")
    expect(page.locator('.chips .chip.on')).to_have_text("Артисты")
    expect(artist).to_be_focused()
    assert scroll.evaluate("el => el.scrollTop") == top
    assert run("fixture.calls.length") == before
    print("ok artist focus and scroll after Back")
    page.get_by_role("button", name="Все", exact=True).click()
    field.fill("короткий")
    expect(page.get_by_text("короткий 5", exact=True)).to_have_count(1)
    page.locator('h2').filter(has_text="Треки").get_by_role("button", name="Показать все").press("Enter", timeout=5000)
    expect(page.locator('.chips .chip.on')).to_have_text("Треки")
    assert not errors, errors
    print("ok five rows with a next page")
    browser.close()
