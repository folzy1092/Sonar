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
            if isinstance(outcome, tuple):
                status, code = outcome
                return route.fulfill(status=status, json={**snapshot, "by": "hidden_owner",
                    "error": {"code": code, "message": "hidden_message"}})
            return route.fulfill(status=outcome, json=snapshot if outcome == 200 else {})
        path = re.sub(r"/p/" + CODE + "$", "/p/index.html", url.path)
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
        if first in (400, 401, 403, 404, 410):
            expect(bad).to_be_visible(timeout=7500)
            expect(failed).not_to_be_visible()
            assert len(attempts) == 1
        else:
            expect(failed).to_be_visible(timeout=7500)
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


def denied(browser, status, code, state):
    context = browser.new_context(viewport={"width": 320, "height": 640})
    try:
        attempts = fixture(context, (status, code))
        page = context.new_page()
        page.add_init_script("""const original = window.fetch
          window.fetch = (url, options) => {
            if (String(url).includes('/api/share/p/')) {
              document.title = 'Net test'
              document.querySelector('meta[property="og:description"]').content = 'hidden_owner'
            }
            return original(url, options)
          }
        """)
        page.goto(f"{ORIGIN}/en/p/{CODE}")
        panel = page.locator(f'[data-denied="{state}"]' if state else "[data-bad]")
        expect(panel).to_be_visible()
        expect(page.locator("[data-body]")).to_be_hidden()
        expect(page.locator("[data-retry]")).to_be_hidden()
        assert len(attempts) == 1
        assert page.locator("[data-rows] li, iframe, [data-open][href], [data-backdrop][src]").count() == 0
        assert not any(value in page.content() for value in ("hidden_owner", "hidden_message", "Net test", "Synthetic track"))
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        if state == "closed":
            page.locator("[data-recheck]").press("Enter")
            expect(page.locator("[data-title]")).to_have_text("Net test")
            expect(panel).to_be_hidden()
            assert len(attempts) == 2
        else:
            expect(panel.locator("button")).to_have_count(0)
            assert panel.locator("a").evaluate("a=>a.href").rstrip("/") == ORIGIN + "/en"
    finally:
        context.close()


def restore(browser):
    context = browser.new_context(user_agent="Mozilla/5.0 (Linux; Android 15)")
    try:
        attempts = fixture(context, 200)
        page = context.new_page()
        page.goto(f"{ORIGIN}/en/p/{CODE}")
        expect(page.locator("[data-title]")).to_have_text("Net test")
        # Синтетическое восстановление BFCache не зависит от того, кеширует ли CI контекст с route.
        page.evaluate("""() => {
          document.querySelector('meta[property="og:title"]').content='Net test'
          dispatchEvent(new PageTransitionEvent('pagehide', {persisted:true}))
        }""")
        assert "Net test" not in page.content()
        assert "Synthetic track" not in page.content()
        assert page.locator("[data-open][href]").count() == 0
        assert len(attempts) == 1
        page.route("**" + API_PATH, lambda r: r.fulfill(status=403, json={"error":{"code":"share_closed"}}), times=1)
        page.evaluate("dispatchEvent(new PageTransitionEvent('pageshow', {persisted:true}))")
        expect(page.locator('[data-denied="closed"]')).to_be_visible()
        assert "Net test" not in page.content()
        page.locator("[data-recheck]").press("Enter")
        expect(page.locator("[data-title]")).to_have_text("Net test")
        expect(page.locator("[data-rows] a")).to_have_count(1)
        expect(page.locator("[data-open]")).to_have_attribute("href", f"sonar://playlist/{CODE}")
        assert len(attempts) == 2
    finally:
        context.close()


def live_access(browser, mode):
    context = browser.new_context(reduced_motion="reduce", user_agent="Mozilla/5.0 (Linux; Android 15)")
    requests = []
    revoked = False

    def serve(route):
        method = route.request.method
        requests.append(method)
        if method == "HEAD":
            return route.fulfill(status=405 if mode == "legacy" else 403 if revoked else 200, body="")
        if revoked:
            return route.fulfill(status=403, json={"error": {"code": "share_closed"}})
        return route.fulfill(json={**snapshot, "by": "hidden_owner", "cover": "https://i1.sndcdn.com/album.jpg"})

    def hidden(value):
        page.evaluate("""v => {
          Object.defineProperty(document, 'hidden', { configurable: true, value: v })
          document.dispatchEvent(new Event('visibilitychange'))
        }""", value)
        page.clock.run_for(10)

    try:
        fixture(context, 200)
        page = context.new_page()
        page.route("**" + API_PATH, serve)
        page.clock.install()
        page.goto(f"{ORIGIN}/en/p/{CODE}")
        expect(page.locator("[data-title]")).to_have_text("Net test")
        expect(page.locator("[data-backdrop]")).to_have_attribute("src", "https://i1.sndcdn.com/album.jpg")
        page.locator("[data-listen]").press("Enter")
        frame = page.locator("[data-frame] iframe")
        expect(frame).to_have_count(1)
        frame.evaluate("e=>e.dataset.original='yes'")
        assert requests == ["GET"]
        if mode == "return":
            hidden(True)
            page.clock.fast_forward(120_000)
            assert requests == ["GET"]
            revoked = True
            hidden(False)
        else:
            with page.expect_response(lambda r: r.request.method == "HEAD"):
                page.clock.fast_forward(60_100)
            assert requests == ["GET", "HEAD"]
            expect(frame).to_have_attribute("data-original", "yes")
            revoked = True
            hidden(True)
            hidden(False)
            page.clock.run_for(500)
            assert requests == ["GET", "HEAD"]
            page.clock.fast_forward(61_000)
            if mode == "legacy":
                assert requests == ["GET", "HEAD"]
                expect(frame).to_have_attribute("data-original", "yes")
                return
        expect(page.locator('[data-denied="closed"]')).to_be_visible()
        assert requests == ["GET", "HEAD", "GET"] if mode == "return" else requests == ["GET", "HEAD", "HEAD", "GET"]
        assert page.locator("iframe, [data-backdrop][src], [data-rows] li, [data-open][href]").count() == 0
        assert not any(s in page.content() for s in ("Net test", "Synthetic track", "hidden_owner", "album.jpg"))
        revoked = False
        page.locator("[data-recheck]").press("Enter")
        expect(page.locator("[data-title]")).to_have_text("Net test")
        expect(frame).to_have_count(0)
    finally:
        context.close()


def narrow(browser):
    context = browser.new_context(user_agent="Mozilla/5.0 (Linux; Android 15)", reduced_motion="reduce",
                                  viewport={"width": 320, "height": 700})
    try:
        fixture(context, 200)
        page = context.new_page()
        for lang in ("", "/en", "/uk", "/es", "/de", "/pl"):
            page.goto(f"{ORIGIN}{lang}/p/{CODE}")
            expect(page.locator("[data-open]")).to_have_attribute("href", f"sonar://playlist/{CODE}")
            expect(page.locator("[data-rows] a")).to_be_visible()
            assert page.locator("[data-install]").first.evaluate("e=>e.hash") == "#android"
            page.evaluate("document.fonts.ready")
            assert page.locator("[data-rows] a").evaluate("e=>e.getBoundingClientRect().bottom < innerHeight")
            for long in (False, True):
                if long:
                    page.locator("[data-title]").evaluate("e=>e.textContent='A'.repeat(160)")
                assert page.evaluate("""() => document.documentElement.scrollWidth <= innerWidth &&
                   [...document.querySelectorAll('.hero .actions .btn')].every(b => {
                      const r = b.getBoundingClientRect()
                      return r.x>=0 && r.right<=innerWidth && r.height>=44 && b.scrollWidth<=b.clientWidth+1
                   })"""), (lang, long)
    finally:
        context.close()


def playback(browser):
    context = browser.new_context(user_agent="Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
                                  viewport={"width": 390, "height": 844})
    context.add_init_script("""document.addEventListener('click', e => {
      if (e.target.closest('[data-open]')) e.preventDefault()
    },true)""")
    try:
        fixture(context, 200)
        page = context.new_page()
        page.goto(f"{ORIGIN}/en/p/{CODE}")
        page.locator("[data-cookie-ok]").click(timeout=5000)
        expect(page.locator("[data-cookie-notice]")).to_have_count(0)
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
        assert page.locator("[data-install]").first.evaluate("e=>e.hash") == "#windows"
        assert page.locator("[data-next]").evaluate("""b=>b.getBoundingClientRect().top >
          document.querySelector('[data-listen]').getBoundingClientRect().bottom""")
        page.locator("[data-open]").press("Enter")
        expect(frame).to_have_count(0)
        expect(page.locator("[data-playlist-player]")).to_be_hidden()
        play.click()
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


def share_links(browser):
    for platform,ua in [
        ("Windows", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"),
        ("iPhone", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)"),
        ("Android", "Mozilla/5.0 (Linux; Android 15; Pixel 8)"),
        ("Linux", "Mozilla/5.0 (X11; Linux x86_64)"),
    ]:
        context = browser.new_context(viewport={"width":320,"height":700},user_agent=ua)
        try:
            fixture(context, 200)
            page = context.new_page()
            page.add_init_script("""Object.defineProperty(navigator,'clipboard',{value:{writeText: async t => {
              if (window.rejectCopy) throw new Error('not available')
              window.copiedURL=t
            }},configurable:true})
            document.addEventListener('click',e=>{if(e.target.closest('[data-open]'))e.preventDefault()},true)""")
            page.goto(f"{ORIGIN}/en/p/{CODE}?extra=discard#private")
            expect(page.locator("[data-title]")).to_have_text("Net test")
            assert not page.locator("iframe").count()
            expect(page.locator("[data-rows] a").first).to_have_attribute("aria-label", "Open track: Synthetic track — Test artist")
            if platform != "Linux":
                expect(page.locator("[data-open]")).to_have_attribute("href",f"sonar://playlist/{CODE}")
                page.locator("[data-open]").press("Enter")
                expect(page.locator("[data-open-help]")).to_be_visible()
            else:
                expect(page.locator("[data-open]")).to_be_hidden()
            page.locator("[data-copy]").press("Enter")
            expect(page.locator("[data-copy-status]")).to_have_text("Link copied")
            assert page.evaluate("window.copiedURL") == f"{ORIGIN}/en/p/{CODE}"
            page.evaluate("window.rejectCopy=true")
            page.locator("[data-copy]").press("Enter")
            expect(page.locator("[data-copy-url]")).to_have_value(f"{ORIGIN}/en/p/{CODE}")
            expect(page.locator("[data-copy-url]")).to_be_focused()
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
        finally:
            context.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for outcome in (503, 429, 404, 400, 401, 403, 410, "malformed", "offline", "stall"):
            run(browser, outcome)
            print("Response", outcome, "OK")
        run(browser, 503, mobile=True)
        denied(browser, 403, "share_closed", "closed")
        denied(browser, 410, "share_expired", "expired")
        denied(browser, 404, "share_deleted", "deleted")
        denied(browser, 404, "share_closed", None)
        restore(browser)
        for mode in ("return", "visible", "legacy"):
            live_access(browser, mode)
        print("Access, BFCache, visibility, periodic HEAD and 405 OK")
        narrow(browser)
        print("Layout OK")
        playback(browser)
        share_links(browser)
        browser.close()
        print("PASS: /p/ denied states and privacy, bounded manual retry, playback, compact view in 6 languages")
