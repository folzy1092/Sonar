"""WIN-A02. Живые SidePane и TrackMenu с локальной очередью и без декодера."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5293").rstrip("/") + "/tests/queue/preview.html"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--disable-gpu", "--no-proxy-server"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru", reduced_motion="reduce")
    errors = []
    page.on("pageerror", lambda error: (errors.append(str(error)), print(error)))
    page.route("https://**", lambda route: route.abort())
    page.goto(url, wait_until="domcontentloaded", timeout=60000)
    page.wait_for_function("!!window.fixture", timeout=60000)
    rows = page.locator(".row.queue")
    expect(rows).to_have_count(6)
    expect(page.locator(".row.queue.current")).to_have_count(1)
    rows.nth(2).press("Enter")
    assert page.evaluate("fixture.toggles") == ["toggle"]
    rows.nth(0).press("Enter")
    assert page.evaluate("fixture.loads") == [101]
    assert page.evaluate("fixture.toggles") == ["toggle"]
    expect(rows.nth(0).and_(page.locator(".current"))).to_have_count(1)
    rows.nth(4).click(button="right")
    remove = page.get_by_text("Убрать из очереди", exact=True)
    expect(remove).to_be_visible()
    page.evaluate("fixture.player.removeUpcomingEntry(104)")
    remove.click()
    expect(rows).to_have_count(4)
    assert page.evaluate("fixture.player.entryIds") == [101, 102, 103, 106]
    assert not errors, errors
    print("OK: current, history, remove duplicate after queue shift")
    browser.close()
