"""Built-page handoff smoke. Run npm run build in site/, install Python Playwright/Chromium,
then run this file. SONAR_CHROMIUM may point to a local Chromium executable.
All assets and track data are served by a local route handler; no provider/network required.
"""
import base64
import json
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright

SITE = Path(os.getenv("SONAR_TEST_DIST", Path(__file__).resolve().parents[1] / "dist")).resolve()
ORIGIN = "http://sonar.test"
CODE = "1234AbC"
TRACK = {"v": 1, "t": "Synthetic track", "a": "Test artist", "src": "sc", "ids": {"sc": "123"}}
LEGACY = "#" + base64.urlsafe_b64encode(json.dumps(TRACK).encode()).decode().rstrip("=")


UNRELATED = "#" + base64.urlsafe_b64encode(json.dumps({**TRACK, "t": "Unrelated demo", "ids": {"sc": "456"}}).encode()).decode().rstrip("=")


def fulfill(route):
    url = urlparse(route.request.url)
    if url.hostname != "sonar.test":
        return route.abort()
    path = url.path
    if path in {f"/api/share/{CODE}", f"/api/share/p/{CODE}/track/sc:123"}:
        return route.fulfill(json=TRACK)
    if path.startswith("/en/t/"):
        path = "/en/t/index.html"
    file = (SITE / path.lstrip("/")).resolve()
    if SITE not in file.parents or not file.is_file():
        return route.fulfill(status=404, body="")
    return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0] or "application/octet-stream")


def blocked_launch(context):
    """Имитируем отсутствие обработчика протокола. Нативное приложение не запускается."""
    context.add_init_script("""window.attempts = []
      document.addEventListener('click', event => {
        const link = event.target.closest('[data-open]')
        if (link) {
          event.preventDefault()
          attempts.push(link.href)
        }
      }, true)
    """)


def unsupported(browser, ua):
    context = browser.new_context(user_agent=ua, viewport={"width":320,"height":700})
    context.route("**/*", fulfill)
    blocked_launch(context)
    page = context.new_page()
    page.goto(f"{ORIGIN}/en/t/{CODE}", wait_until="domcontentloaded")
    page.locator("[data-unsupported]").wait_for()
    assert not page.locator("[data-open]").get_attribute("href")
    assert not page.locator("[data-open]").is_visible()
    assert not page.locator("[data-actions]").is_visible()
    assert page.locator(".hero + [data-where] a").first.is_visible()
    assert page.evaluate("attempts") == []
    assert page.url == f"{ORIGIN}/en/t/{CODE}"
    context.close()


def preview_handoff(context, service, *, playing):
    """The provider frame must not keep playing when the listener hands off to the app."""
    track_id = "123" if service == "sc" else "AbCdEf_1234"
    track = {**TRACK, "src": service, "ids": {service: track_id}, "play": service}
    postcard = base64.urlsafe_b64encode(json.dumps(track).encode()).decode().rstrip("=")
    page = context.new_page()
    # Simulate the real embed's protocol without touching a provider. The YouTube
    # fixture deliberately stays pending: merely sending pause would race its autoplay.
    provider = "https://w.soundcloud.com/player/**" if service == "sc" else "https://www.youtube-nocookie.com/embed/**"
    body = ("""<script>
window.addEventListener('message', e => {
  const cmd = JSON.parse(e.data);
  if (e.source === parent && cmd.method === 'addEventListener' && cmd.value === 'play') {
    parent.postMessage({method:'play'}, '*');
  }
});
parent.postMessage({method:'ready'}, '*');
</script>""" if playing else "<p>Not ready yet</p>")
    page.route(provider, lambda route: route.fulfill(content_type="text/html", body=body))
    page.goto(f"{ORIGIN}/en/t/#{postcard}", wait_until="domcontentloaded")
    listen, app = page.locator("[data-listen]"), page.locator("[data-open]")
    listen.wait_for(state="visible")
    assert app.get_attribute("href") == f"sonar://track/{service}:{track_id}"
    assert not page.locator("iframe").count()  # viewing a card is silent
    listen.click()
    page.locator("iframe").wait_for(state="attached")
    if playing:
        page.locator("[data-live]").wait_for(state="visible")
        assert "is-playing" in (listen.get_attribute("class") or "")
    else:
        assert listen.is_disabled()
    page.set_viewport_size({"width":320,"height":720})
    assert page.locator("[data-actions]").evaluate("""el=>[...el.querySelectorAll('.btn:not([hidden])')].every(b=>{
      const r=b.getBoundingClientRect()
      return r.x>=0 && r.right<=innerWidth && r.height>=44 && b.scrollWidth<=b.clientWidth+1
    })""")
    app.click()
    assert page.evaluate("attempts") == [app.get_attribute("href")]
    assert not page.locator("iframe").count(), "preview survived the application handoff"
    assert listen.is_enabled() and listen.is_visible()
    assert not page.locator("[data-live]").is_visible()
    assert page.locator("[data-open-help]").is_visible()
    # If the browser refuses the external protocol, the listener may explicitly restart preview.
    listen.click()
    page.locator("iframe").wait_for(state="attached")
    assert page.locator("iframe").count() == 1
    page.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for ua in ("Mozilla/5.0 (X11; Linux x86_64)", "Mozilla/5.0 (Macintosh; Intel Mac OS X)", "Other"):
            unsupported(browser, ua)
        for platform, ua, touch in (
            ("windows", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", False),
            ("ios", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)", True),
            ("ios", "Mozilla/5.0 (Macintosh; Intel Mac OS X)", True),
            ("android", "Mozilla/5.0 (Linux; Android 15)", True),
        ):
            context = browser.new_context(user_agent=ua, has_touch=touch)
            if touch:
                context.add_init_script("Object.defineProperty(navigator,'maxTouchPoints',{value:5})")
            context.route("**/*", fulfill)
            blocked_launch(context)
            for suffix in (LEGACY, CODE, f"{CODE}/sc:123", CODE + UNRELATED, f"{CODE}/sc:123" + UNRELATED):
                page = context.new_page()
                page.goto(f"{ORIGIN}/en/t/{suffix}", wait_until="domcontentloaded")
                button = page.locator("[data-open]")
                button.wait_for(state="visible")
                assert button.get_attribute("href") == "sonar://track/sc:123"
                assert not page.locator("[data-listen]").is_visible()
                assert not page.locator("[data-open-help]").is_visible()
                assert not page.locator("iframe").count()
                assert page.evaluate("attempts") == []
                assert page.locator("[data-install]").first.evaluate("e=>e.href") == f"{ORIGIN}/en/download#{platform}"
                button.press("Enter")
                assert page.locator("[data-open-help]").is_visible()
                assert page.locator("[data-open-help] a").evaluate("e=>e.href") == f"{ORIGIN}/en/download#{platform}"
                page.evaluate("dispatchEvent(new Event('pageshow'));document.dispatchEvent(new Event('visibilitychange'))")
                assert page.evaluate("attempts") == ["sonar://track/sc:123"]
                assert page.url == f"{ORIGIN}/en/t/{suffix}"
                assert page.locator("[data-title]").inner_text() == TRACK["t"]
                print(ua.split("(")[1].split(";")[0], "legacy" if suffix.startswith("#") else suffix, "OK")
                page.close()
            for suffix in ("bad" + UNRELATED, "0000000" + UNRELATED, f"{CODE}/sc:999" + UNRELATED):
                page = context.new_page()
                page.goto(f"{ORIGIN}/en/t/{suffix}", wait_until="domcontentloaded")
                page.locator("[data-bad]").wait_for(state="visible")
                assert not page.locator("[data-open]").is_visible()
                assert not page.locator("[data-body]").is_visible()
                print("Unresolved path stays unresolved OK")
                page.close()
            for service, playing in (("sc", True), ("yt", False)):
                preview_handoff(context, service, playing=playing)
                print("Preview handoff", service, "OK")
            context.close()
        browser.close()
