"""Public /p/ loading, HTTP classification and manual retry (mock browser I/O only).
Build site/, then run python tests/list_network_smoke.py with Playwright.
SONAR_SITE_DIST and SONAR_CHROMIUM may override build and Chromium binary.
"""
import mimetypes
import os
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
        if url.hostname in ("w.soundcloud.com", "www.youtube-nocookie.com"):
            return route.fulfill(content_type="text/html", body="<p>Mock provider</p>")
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
        path = "/en/p/index.html" if url.path.startswith("/en/p/") else url.path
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
    # Do not let an actual protocol handler open. The stored flag is existing
    # list behaviour, not part of this test.
    page.add_init_script("sessionStorage.setItem('sonar-open','1')")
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
            if mobile:
                expect(page.locator("[data-open]")).to_have_attribute("href", f"sonar://playlist/{CODE}")
    finally:
        context.close()


def playback(browser):
    context = browser.new_context(viewport={"width": 390, "height": 844})
    try:
        fixture(context, 200)
        page = context.new_page()
        page.goto(f"{ORIGIN}/en/p/{CODE}")
        play = page.locator("[data-listen]")
        frame = page.locator("[data-frame] iframe")
        expect(play).to_be_visible()
        expect(frame).to_have_count(0)
        play.click()
        expect(frame).to_have_count(1)
        assert "w.soundcloud.com" in frame.get_attribute("src")
        sc = page.frame_locator("[data-frame] iframe").locator("p")
        sc.evaluate("() => parent.postMessage({method:'play'}, '*')")
        expect(play).to_have_text("Pause")
        sc.evaluate("() => parent.postMessage({method:'finish'}, '*')")
        expect(frame).to_have_count(0)
        expect(page.locator("[data-playlist-player]")).to_be_hidden()
        play.click()
        sc.evaluate("() => parent.postMessage({method:'error'}, '*')")
        expect(page.locator("[data-notice]")).to_be_visible()
        expect(frame).to_have_count(0)
        expect(page.locator("[data-service]")).to_be_visible()
        snapshot["tracks"].extend([
            {"ref": "yt:abcdefghijk", "title": "Video", "artist": "Test"},
            {"ref": "ym:345", "title": "External", "artist": "Test"},
        ])
        page.reload()
        play.click()
        sc.evaluate("() => parent.postMessage({method:'finish'}, '*')")
        expect(frame).to_have_count(1)
        assert "youtube-nocookie.com" in frame.get_attribute("src")
        page.locator("[data-next]").click()
        expect(frame).to_have_count(0)
        expect(page.locator("[data-service]")).to_have_attribute("href", "https://music.yandex.ru/track/345")
        expect(page.locator("[data-next]")).to_be_disabled()
    finally:
        del snapshot["tracks"][1:]
        context.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for outcome in (503, 429, 404, 400, "malformed", "offline", "stall"):
            run(browser, outcome)
        run(browser, 503, mobile=True)
        playback(browser)
        browser.close()
        print("PASS: /p/ 400/404, 429/503, offline, malformed, bounded stall/retry, iPhone-UA handoff link")
