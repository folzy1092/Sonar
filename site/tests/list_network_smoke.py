"""Public /p/ loading, HTTP classification and manual retry (mock browser I/O only).
Build site/, then run python tests/list_network_smoke.py with Playwright.
SONAR_SITE_DIST and SONAR_CHROMIUM may override build and Chromium binary.
"""
import mimetypes
import os
import re
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright

DIST = Path(os.environ.get("SONAR_SITE_DIST", Path(__file__).resolve().parents[1] / "dist")).resolve()
ORIGIN = "http://sonar.test"
CODE = "1234AbC"
API_PATH = f"/api/share/p/{CODE}"
snapshot = {"v": 1, "kind": "playlist", "name": "Net test",
            "total": 1, "tracks": [{"ref": "sc:123", "title": "Synthetic track", "artist": "Test artist"}]}


def fixture(context, first):
    attempts = []

    def serve(route):
        url = urlparse(route.request.url)
        if url.hostname != "sonar.test":
            return route.abort()
        if url.path == API_PATH:
            attempts.append(1)
            outcome = first if len(attempts) == 1 and first != "stall" else 200
            if outcome == "offline":
                return route.abort("internetdisconnected")
            if outcome == "malformed":
                return route.fulfill(status=200, json={"v": 999})
            return route.fulfill(status=outcome, json=snapshot if outcome == 200 else {})
        match = re.match(r"^((?:/[a-z]{2})?/p)/", url.path)
        path = match[1] + "/index.html" if match else url.path
        file = (DIST / path.lstrip("/")).resolve()
        if DIST not in file.parents or not file.is_file():
            return route.fulfill(status=404, body="")
        return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0] or "application/octet-stream")

    context.route("**/*", serve)
    return attempts


def run(browser, first, mobile=False):
    ua = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)" if mobile else None
    context = browser.new_context(**({"user_agent": ua} if ua else {}))
    attempts = fixture(context, first)
    page = context.new_page()
    if first == "stall":
        page.clock.install()
        page.add_init_script("""(() => {
          const fetch0 = window.fetch;
          window.fetch = (input, init) => {
            if (String(input).includes('/api/share/p/') && !window.started) {
              window.started = true;
              return new Promise((resolve, reject) => {
                if (init?.signal) init.signal.addEventListener('abort', () => {
                  window.deadlineFired = true; reject(new DOMException('timeout', 'AbortError'));
                }, {once: true});
              });
            }
            return fetch0(input, init)
          };
        })()""")
    try:
        page.goto(f"{ORIGIN}/en/p/{CODE}", wait_until="domcontentloaded")
        if first == "stall":
            expect(page.locator("[data-loading]")).to_be_visible(timeout=2000)
            page.clock.run_for(8100)
            assert page.evaluate("window.deadlineFired === true")
        bad = page.locator("[data-bad]")
        failed = page.locator("[data-failed]")
        retry = page.get_by_role("button", name="Try again")
        if first in (400, 404):
            expect(bad).to_be_visible(timeout=2500)
            expect(failed).not_to_be_visible()
            assert len(attempts) == 1
        else:
            expect(failed).to_be_visible(timeout=2500)
            expect(bad).not_to_be_visible()
            expect(retry).to_be_enabled()
            retry.click()
            expect(page.locator("[data-title]")).to_have_text("Net test")
            expect(failed).not_to_be_visible()
            expect(page.locator("[data-loading]")).not_to_be_visible()
            assert len(attempts) == (1 if first == "stall" else 2), "one request per attempt, no automatic duplicate"
            expect(page.locator("[data-open]")).to_be_visible()
            expect(page.locator("[data-open]")).to_have_attribute("href", f"sonar://playlist/{CODE}")
    finally:
        context.close()


def handoff(browser, user_agent, width, color_scheme, fail_copy=False, lang="en"):
    context = browser.new_context(user_agent=user_agent, viewport={"width": width, "height": 800},
                                  color_scheme=color_scheme, reduced_motion="reduce")
    attempts = fixture(context, 200)
    page = context.new_page()
    page.add_init_script(f"""Object.defineProperty(navigator, 'clipboard', {{value: {{writeText: async (s) => {{
      if ({str(fail_copy).lower()}) throw new Error('denied'); window.copiedUrl = s;
    }}}}}});""")
    try:
        url = f"{ORIGIN}/{lang}/p/{CODE}"
        page.goto(url + "?unused=sample#unused", wait_until="domcontentloaded")
        primary = page.locator("[data-open]")
        expect(primary).to_be_visible()
        expect(primary).to_have_attribute("href", f"sonar://playlist/{CODE}")
        expect(page.locator(".actions a").nth(1)).to_have_attribute("href", f"/{lang}/download")
        expect(page.locator("[data-open-help]")).not_to_be_visible()
        page.wait_for_timeout(650)
        assert page.url == url + "?unused=sample#unused", "must not navigate automatically"
        assert page.evaluate("sessionStorage.getItem('sonar-open') === null")
        assert len(attempts) == 1
        # Observe the real anchor click without invoking a machine protocol handler.
        primary.evaluate("el => el.addEventListener('click', e => { window.clickedHref = el.href; e.preventDefault(); })")
        primary.focus()
        primary.press("Enter")
        expect(page.locator("[data-open-help]")).to_be_visible()
        assert page.evaluate("window.clickedHref") == f"sonar://playlist/{CODE}"
        row = page.locator(".row").first
        expect(row).to_have_attribute("href", f"/{lang}/t/{CODE}/sc:123")
        assert "Synthetic track" in row.get_attribute("aria-label")
        page.locator("[data-copy]").click()
        if fail_copy:
            field = page.locator("[data-copy-url]")
            expect(field).to_be_visible()
            expect(field).to_have_value(url)
            assert field.evaluate("el => el.selectionStart === 0 && el.selectionEnd === el.value.length")
        else:
            assert page.evaluate("window.copiedUrl") == url
            expect(page.locator("[data-copy-url]")).not_to_be_visible()
        expect(page.locator("[data-copy-status]")).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        for action in page.locator(".actions a").all():
            box = action.bounding_box()
            assert box and box['height'] >= 44 and box['x'] >= 0 and box['x'] + box['width'] <= width + 1
        if lang == 'en':
            page.goto(f"{ORIGIN}/en/p/short", wait_until="domcontentloaded")
            expect(page.locator("[data-bad]")).to_be_visible()
            expect(page.locator("[data-open]")).not_to_be_visible()
            assert len(attempts) == 1, "invalid code cannot trigger an API call"
    finally:
        context.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for outcome in (503, 429, 404, 400, "malformed", "offline", "stall"):
            run(browser, outcome)
        run(browser, 503, mobile=True)
        for scheme in ("light", "dark"):
            handoff(browser, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", 1280, scheme)
            handoff(browser, "Mozilla/5.0 (Linux; Android 15)", 360, scheme, fail_copy=True)
            handoff(browser, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)", 320, scheme, lang="de")
        browser.close()
        print("PASS: /p/ 400/404, 429/503, offline, malformed, bounded stall/retry, all-platform explicit handoff, keyboard, copy fallback, 320/360/1280 light/dark")
