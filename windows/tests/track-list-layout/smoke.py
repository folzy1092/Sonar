"""From windows/ run npm run dev, then python tests/track-list-layout/smoke.py.
Requires Python Playwright; SONAR_CHROMIUM and SONAR_FIXTURE can override the browser and URL.
"""
import os

from playwright.sync_api import sync_playwright, expect


def lefts(rows, selector):
    return rows.locator(selector).evaluate_all("els => els.map(el => el.getBoundingClientRect().left)")


def check_positions(page, rows):
    for width, scale in [(1437, 1), (1024, 1.25), (640, 1), (360, 1.25)]:
        page.set_viewport_size({"width": width, "height": 800})
        page.evaluate("scale => document.documentElement.style.setProperty('--fs', scale)", scale)
        counters = lefts(rows, ".plays svg")
        assert len(counters) == 3  # No invented count on the remaining row.
        for points in [lefts(rows, ".album"), counters, lefts(rows, ".dur")]:
            assert max(points) - min(points) < 1, (width, scale, points)
        assert page.locator(".tracks").evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        assert rows.evaluate_all("""els => els.every(el => {
          const note = el.querySelector('.album').getBoundingClientRect()
          const meta = el.querySelector('.meta').getBoundingClientRect()
          const controls = el.querySelector('.end').getBoundingClientRect()
          const separate = (a,b) => a.right <= b.left+1 || b.right <= a.left+1 ||
                                    a.bottom <= b.top+1 || b.bottom <= a.top+1
          return el.scrollWidth <= el.clientWidth+1 &&
                 separate(note, meta) && separate(note, controls) && separate(meta, controls)
        })""")


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
    page = browser.new_page(locale="ru-RU")
    origin = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5173/tests/track-list-layout/fixture.html")
    for mode in ["capsule", "playlist", "smart", "shared"]:
        page.goto(f"{origin}?mode={mode}")
        rows = page.locator(".tracks .row")
        expect(rows).to_have_count(4)
        check_positions(page, rows)
        if mode == "playlist":
            expect(rows.nth(0).get_by_role("button", name="Найти в сервисах", exact=True)).to_have_count(1)
            expect(page.locator(".drag[draggable=true]")).to_have_count(4)
            page.get_by_role("button", name="Выбрать треки").click()
            rows.nth(1).press("Enter")
            expect(rows.nth(1)).to_have_attribute("aria-pressed", "true")
            expect(page.locator(".adder")).to_have_count(1)
            check_positions(page, rows)
        if mode == "capsule":
            page.get_by_placeholder("Найти").fill("Track 2")
            expect(rows).to_have_count(1)
            expect(rows.locator(".album")).to_contain_text("Example Artist")
        print(f"{mode}: OK", flush=True)
    browser.close()
