"""Локальная сборка #features. Измеряем отрисованные подписи и строки в границах карточек."""
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()


def serve(route):
    url = urlparse(route.request.url)
    if url.hostname != "sonar.test" or url.path.startswith("/api/"):
        return route.abort()
    file = (DIST / url.path.lstrip("/")).resolve()
    if file.is_dir():
        file /= "index.html"
    if DIST not in file.parents or not file.is_file():
        return route.fulfill(status=404, body="")
    return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0] or "application/octet-stream")


def test_features():
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for lang in ("de/", "uk/", "es/", "pl/", "en/", ""):
            page = browser.new_page(viewport={"width": 320, "height": 840}, reduced_motion="reduce",
                                    service_workers="block")
            page.route("**/*", serve)
            page.goto("https://sonar.test/" + lang)
            features = page.locator("#features")
            features.scroll_into_view_if_needed()
            assert features.locator(".feat").count() == 10
            for width in (320, 375, 768, 1240, 1920):
                page.set_viewport_size({"width": width, "height": 840})
                page.evaluate("document.fonts.ready")
                clipped = features.evaluate("""root => {
                    const issues = []
                    for (const item of root.querySelectorAll('.row, .chip, .lyrics .line, .feat__title, .feat__text')) {
                        const space = item.closest('.feat__art, .feat__body').getBoundingClientRect()
                        const box = item.getBoundingClientRect()
                        if (box.left < space.left - 1 || box.right > space.right + 1 ||
                            box.top < space.top - 1 || box.bottom > space.bottom + 1 ||
                            item.scrollWidth > item.clientWidth + 1)
                            issues.push([item.className, item.textContent.trim(), box.width, box.height])
                    }
                    return issues
                }""")
                assert not clipped, (lang, width, clipped)
            page.close()
        browser.close()


if __name__ == "__main__":
    test_features()
