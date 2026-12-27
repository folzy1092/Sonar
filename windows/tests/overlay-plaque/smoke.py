"""Browser-rendered native plaque; IPC is mocked, monitor placement is not tested."""
import os
from playwright.sync_api import sync_playwright, expect
url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5187/tests/overlay-plaque/")
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--no-sandbox"])
    for mode, width, height, scale in (("card", 240, 44, 100), ("card", 340, 58, 100), ("island",173,34,100), ("island",245,41,100), ("island",346,68,200), ("card",510,87,150)):
        p = browser.new_page(viewport={"width":width,"height":height}, locale="ru-RU")
        p.route("https://**/*", lambda route: route.abort())
        errors = []
        p.on("pageerror", lambda e: errors.append(str(e)))
        p.goto(url)
        p.wait_for_function("!!window.fixture")
        p.evaluate("([m,s]) => fixture.apply(m,s)", [mode,scale])
        plaque = p.locator(".mini.overlay")
        expect(plaque.locator(".meta b")).to_have_text("A very long title with enough text to require ellipsis")
        # No cover, controls, or close button overlap; all fit the bounds at the configured zoom.
        bounds = [plaque.locator(sel).bounding_box() for sel in (".art", ".meta", ".ctl", ".x")]
        assert all(r["x"] >= 0 and r["y"] >= 0 and r["x"] + r["width"] <= width + 1 and r["y"] + r["height"] <= height + 1 for r in bounds), bounds
        assert all(a["x"] + a["width"] <= b["x"] + 1 for a,b in zip(bounds,bounds[1:])), bounds
        assert bounds[1]["width"] > 10, bounds
        plaque.locator("button.play").click()
        assert p.evaluate("fixture.commands") == ["toggle"]
        plaque.locator("button.play").press("Enter")
        expect(plaque.locator("button.play")).to_be_focused()
        assert p.evaluate("fixture.commands") == ["toggle", "toggle"]
        assert not errors, errors
        print(mode,width,height,scale,"OK")
        p.close()
    browser.close()
