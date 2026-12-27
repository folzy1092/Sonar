"""Built-track keyboard smoke; assets and provider responses are mocked."""
import base64
import json
import os

from playwright.sync_api import expect, sync_playwright
from track_embed_smoke import MOCK, PROVIDER, emit
from track_handoff_smoke import ORIGIN, TRACK, blocked_launch, fulfill

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
    context = browser.new_context(user_agent="Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
    blocked_launch(context)
    context.route("**/*", fulfill)
    page = context.new_page()
    page.route(PROVIDER["sc"], lambda r: r.fulfill(content_type="text/html", body=MOCK))
    page.route("https://lrclib.net/api/get?**", lambda r: r.fulfill(
        json={"syncedLyrics": "[00:04.00]First line\n[00:08.00]\n[00:12.00]Second line\n" +
            "\n".join(f"[{n // 60:02}:{n % 60:02}.00]Line {n}" for n in range(13, 61))},
        headers={"Access-Control-Allow-Origin": "*"},
    ))
    postcard = base64.urlsafe_b64encode(json.dumps({**TRACK, "play": "sc", "d": 120}).encode()).decode().rstrip("=")
    page.goto(f"{ORIGIN}/en/t/#{postcard}", wait_until="domcontentloaded")
    second = page.get_by_role("button", name="Second line", exact=True)
    expect(second).to_be_disabled(timeout=2500)
    expect(page.locator("[data-lines] button")).to_have_count(50)
    page.locator("[data-listen]").click()
    frame = page.locator("iframe").element_handle().content_frame()
    frame.wait_for_function("() => Array.isArray(window.commands)")
    emit(frame, {"method": "ready"})
    expect(second).to_be_enabled()
    first = page.get_by_role("button", name="First line", exact=True)
    first.focus()
    page.keyboard.press("Tab")
    expect(second).to_be_focused()
    emit(frame, {"method":"playProgress","value":{"currentPosition":59000}})
    expect(page.locator("[data-lines] .is-now")).to_have_text("Line 59")
    assert second.evaluate("(e) => {const a=e.getBoundingClientRect(), b=e.closest('ol').getBoundingClientRect();return a.bottom>b.top&&a.top<b.bottom;}")
    page.keyboard.press("Enter")
    frame.wait_for_function("() => commands.some(x => x.method === 'seekTo' && x.value === 12000)")
    frame.evaluate("() => commands.length = 0")
    second.locator("..").click(position={"x": 12, "y": 2})
    frame.wait_for_function("() => commands.some(x => x.method === 'seekTo' && x.value === 12000)")
    page.locator("[data-open]").click()
    expect(second).to_be_disabled()
    expect(page.locator("iframe")).to_have_count(0)
    browser.close()
    print("PASS: lyrics accessible by keyboard only while widget is ready; Enter seeks; handoff disables")
