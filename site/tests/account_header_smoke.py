"""Run in site/ after npm run build with SONAR_CHROMIUM set to a local browser."""
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


def check(browser, width, mode):
    page = browser.new_page(viewport={"width": width, "height": 900}, reduced_motion="reduce")
    posts = []

    def serve(route):
        url = urlparse(route.request.url)
        if url.hostname != "sonar.test":
            return route.abort()
        if route.request.method == "POST":
            posts.append(url.path)
        if url.path == "/api/web/profile":
            return route.fulfill(json={
                "user": {"username": "folzy", "display_name": "ДлинноеИмяБезПробелов" if mode == "long" else "Folzy"},
                "banner_url": "/api/" + mode if mode in ("banner", "broken") else None,
            })
        if url.path == "/api/banner":
            return route.fulfill(content_type="image/svg+xml",
                                 body='<svg xmlns="http://www.w3.org/2000/svg" width="900" height="240"/>')
        if url.path == "/api/broken":
            return route.fulfill(status=404, body="")
        if url.path.startswith("/api/"):
            return route.fulfill(json={})
        path = (DIST / url.path.lstrip("/")).resolve()
        if path.is_dir():
            path = path / "index.html"
        if DIST not in path.parents or not path.is_file():
            return route.fulfill(status=404, body="")
        return route.fulfill(path=path, content_type=mimetypes.guess_type(str(path))[0])

    page.route("**/*", serve)
    page.goto("https://sonar.test/account/#profile")
    hero = page.locator("#profile .hero")
    expect(hero).to_be_visible()
    if mode == "long":
        hero.locator(".hero__name").evaluate("e => e.style.fontSize = '150%'")
    page.evaluate("document.fonts.ready")
    if mode == "banner":
        expect(hero.locator("[data-banner]")).to_be_visible()
        assert hero.bounding_box()["height"] >= 168
    else:
        avatar, name, button = [hero.locator(s).bounding_box() for s in (".avatar", ".hero__name", "[data-logout]")]
        assert button["width"] == button["height"] == 44
        centers = [item["y"] + item["height"] / 2 for item in (avatar, name, button)]
        assert max(centers) - min(centers) < 1 and name["x"] + name["width"] < button["x"]
        assert hero.evaluate("e => e.scrollWidth <= e.clientWidth")
        if mode != "long":
            assert 110 <= hero.bounding_box()["height"] <= 130
    page.locator("#profile").focus()
    page.keyboard.press("Tab")
    logout = hero.locator("[data-logout]")
    expect(logout).to_be_focused()
    assert logout.evaluate("e => getComputedStyle(e).outlineStyle !== 'none' || getComputedStyle(e).boxShadow !== 'none'")
    page.keyboard.press("Enter")
    expect(hero).to_be_hidden()
    assert posts.count("/api/web/logout") == 1
    page.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
        for width in (1280, 390):
            for mode in ("empty", "banner", "broken", "long"):
                check(browser, width, mode)
        browser.close()
        print("PASS: account header, 8 cases")
