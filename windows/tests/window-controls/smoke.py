"""Chromium with simulated Tauri IPC; window operations aren't native in this check."""
import os

from playwright.sync_api import expect, sync_playwright


url = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5187/tests/window-controls/")

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--no-sandbox"])
    for width in map(int, os.getenv("SONAR_WIDTHS", "960,1024,1299,1600").split(",")):
        p = browser.new_page(locale="ru-RU", viewport={"width": width, "height": 720})
        p.route("https://**/*", lambda route: route.abort())
        errors = []
        p.on("pageerror", lambda error: errors.append(str(error)))
        p.goto(url)
        p.wait_for_function("!!window.fixture")
        titlebar = p.locator(".titlebar")
        expect(titlebar).to_have_attribute("data-tauri-drag-region", "")
        assert titlebar.locator("[data-tauri-drag-region]").count() > 0
        for label in ("Новинки", "Свернуть", "Развернуть", "Закрыть"):
            b = titlebar.get_by_role("button", name=label, exact=True)
            b.scroll_into_view_if_needed()
            box = b.bounding_box()
            assert box and box["width"] >= 32 and box["height"] >= 32
            assert box["x"] >= 0 and box["x"] + box["width"] <= width
            glyph = b.locator("svg")
            assert int(glyph.get_attribute("width")) >= 17
        expect(titlebar.get_by_role("button", name="История прослушивания")).to_have_count(0)
        bell = titlebar.get_by_role("button", name="Новинки", exact=True)
        bell.click()
        expect(titlebar.get_by_role("dialog", name="Новинки")).to_be_visible()
        p.keyboard.press("Escape")
        titlebar.get_by_role("button", name="Развернуть").click()
        expect(titlebar.get_by_role("button", name="Восстановить")).to_be_visible()
        titlebar.get_by_role("button", name="Восстановить").click()
        expect(titlebar.get_by_role("button", name="Развернуть")).to_be_visible()
        titlebar.get_by_role("button", name="Свернуть").click()
        titlebar.get_by_role("button", name="Закрыть").click()
        assert p.evaluate("fixture.windowActions") == ["maximize", "maximize", "minimize", "close"]
        mini = p.locator("#mini")
        button = mini.get_by_role("button", name="Громкость", exact=True)
        expect(button).to_have_attribute("aria-expanded", "false")
        html_width = p.evaluate("document.documentElement.scrollWidth")
        assert html_width <= width
        button.click()
        slider = mini.get_by_role("slider", name="Громкость")
        assert slider.bounding_box()["height"] >= 24
        assert button.get_attribute("aria-controls") == slider.get_attribute("id")
        slider.focus()
        slider.press("End")
        expect(slider).to_have_value("1")
        slider.hover()
        p.mouse.wheel(0, 100)
        expect(slider).to_have_value("1")
        p.evaluate("fixture.full()")
        full = p.locator("footer")
        full_slider = full.get_by_role("slider", name="Громкость")
        expect(full_slider).to_have_value("1")
        full_slider.hover()
        p.mouse.wheel(0, -100)
        expect(full_slider).to_have_value("1")
        assert full_slider.bounding_box()["height"] >= 24
        full_slider.focus()
        full_slider.press("Home")
        expect(full_slider).to_have_value("0")
        expect(full.locator(".i-volumeOff")).to_be_visible()
        expect(slider).to_have_value("0")
        p.evaluate("fixture.setMac()")
        expect(titlebar.locator(".lights .light")).to_have_count(3)
        p.evaluate("fixture.queue()")
        queue = p.locator("#queue-demo").get_by_role("radiogroup", name="Положение очереди")
        q = [queue.get_by_role("radio", name=label).locator(".queue") for label in ("Снизу", "Слева", "Справа")]
        bounds = [x.evaluate("(el) => ({x: el.offsetLeft, y: el.offsetTop, w: el.offsetWidth, h: el.offsetHeight})") for x in q]
        assert bounds[0]["w"] > bounds[0]["h"], bounds
        assert bounds[1]["x"] < bounds[2]["x"], bounds
        for x in q:
            expect(x.locator("svg")).to_be_visible()
        assert not errors, errors
        print(f"{width}px: controls, restore label, bell, drag region and keyboard volume and scroll isolation OK")
        p.close()
    browser.close()
