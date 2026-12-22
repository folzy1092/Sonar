"""Built /en/t/ preview smoke with local mock provider documents.
Run npm run build in site/, then python tests/track_embed_smoke.py with
Playwright installed. SONAR_BROWSER selects chromium (default), firefox or
webkit. SONAR_CHROMIUM may point to a local Chromium executable.
"""
import base64
import json
import os
import re
import random
from time import perf_counter

from playwright.sync_api import expect, sync_playwright
from track_handoff_smoke import ORIGIN, TRACK, fulfill

PROVIDER = {
    "yt": "https://www.youtube-nocookie.com/embed/**",
    "sc": "https://w.soundcloud.com/player/**",
}
MOCK = """<!doctype html><meta charset="utf-8"><script>
window.commands = [];
window.addEventListener('message', e => {
  if (e.source === parent) commands.push(JSON.parse(e.data));
});
</script>"""


def start(context, service, *, debug=False):
    page = context.new_page()
    page.set_default_timeout(4000)
    page.clock.install()
    page.route(PROVIDER[service], lambda route: route.fulfill(content_type="text/html", body=MOCK))
    ids = {"yt": "AbCdEf_1234", "sc": "123"}
    data = {**TRACK, "src": service, "ids": {service: ids[service]}, "play": service, "d": 120}
    code = base64.urlsafe_b64encode(json.dumps(data).encode()).decode().rstrip("=")
    page.goto(f"{ORIGIN}/en/t/{'?debug=1' if debug else ''}#{code}", wait_until="domcontentloaded")
    listen = page.locator("[data-listen]")
    listen.wait_for(state="visible")
    assert page.locator("iframe").count() == 0
    start_at = perf_counter()
    listen.click()
    iframe = page.locator("[data-frame] iframe")
    iframe.wait_for(state="attached")
    ui_ms = (perf_counter() - start_at) * 1000
    frame = iframe.element_handle().content_frame()
    frame.wait_for_function("() => Array.isArray(window.commands)")
    assert listen.is_disabled()
    assert not page.locator("[data-live]").is_visible()
    print(f"{service}: harness click incl. Playwright actionability + frame attached {ui_ms:.0f} ms (not audio)")
    return page, frame, listen


def emit(frame, data):
    frame.evaluate("([data, origin]) => parent.postMessage(JSON.stringify(data), origin)", [data, ORIGIN])


def youtube(context):
    page, frame, listen = start(context, "yt")
    try:
        # Valid provider message, but not a readiness acknowledgement.
        emit(frame, {"event": "infoDelivery", "info": {"duration": 120}})
        page.clock.run_for(300)
        assert listen.is_disabled(), "duration-only message unlocked playback before ready"
        emit(frame, {"event": "onReady"})
        expect(page.locator("[data-live]")).to_be_visible()
        expect(page.locator("[data-toggle]")).not_to_have_class(re.compile("is-playing"))
        emit(frame, {"event": "infoDelivery", "info": {"playerState": 3, "currentTime": 12}})
        expect(page.locator("[data-now]")).to_have_text("0:12")
        page.clock.run_for(2300)
        expect(page.locator("[data-now]")).to_have_text("0:12")
        # Buffering can still be paused; clicking must not send another play.
        page.locator("[data-toggle]").click()
        frame.wait_for_function("() => commands.some(x => x.func === 'pauseVideo')")
        emit(frame, {"event": "infoDelivery", "info": {"playerState": 1, "currentTime": 12}})
        expect(page.locator("[data-toggle]")).to_have_class(re.compile("is-playing"))
        page.clock.run_for(1600)
        assert page.locator("[data-now]").inner_text() != "0:12"
        emit(frame, {"event": "infoDelivery", "info": {"playerState": 2, "currentTime": 21}})
        expect(page.locator("[data-now]")).to_have_text("0:21")
        page.clock.run_for(1400)
        expect(page.locator("[data-now]")).to_have_text("0:21")
        page.locator("[data-toggle]").click()
        frame.wait_for_function("() => commands.some(x => x.func === 'playVideo')")
        expect(page.locator("[data-toggle]")).not_to_have_class(re.compile("is-playing"))
    finally:
        page.close()


def timeout_retry(context):
    page, frame, listen = start(context, "yt")
    try:
        frame.wait_for_function("() => commands.some(x => x.event === 'listening')")
        page.clock.run_for(13000)
        expect(page.locator("[data-frame] iframe")).to_have_count(0)
        expect(page.locator("[data-noplayer]")).to_be_visible()
        expect(listen).to_be_enabled()
        expect(page.locator("[data-links] a").first).to_be_visible()
        listen.click()
        expect(page.locator("[data-frame] iframe")).to_have_count(1)
        expect(page.locator("[data-noplayer]")).not_to_be_visible()
        page.evaluate("window.dispatchEvent(new Event('pagehide'))")
        expect(page.locator("[data-frame] iframe")).to_have_count(0)
        page.clock.run_for(13000)
        expect(page.locator("[data-noplayer]")).not_to_be_visible()
    finally:
        page.close()


def soundcloud(context):
    page, frame, listen = start(context, "sc")
    try:
        emit(frame, {"method": "ready"})
        expect(page.locator("[data-live]")).to_be_visible()
        frame.wait_for_function("() => commands.some(x => x.method === 'addEventListener' && x.value === 'playProgress')")
        page.locator("[data-toggle]").click()
        frame.wait_for_function("() => commands.some(x => x.method === 'play')")
        expect(page.locator("[data-toggle]")).not_to_have_class(re.compile("is-playing"))
        emit(frame, {"method": "playProgress", "value": {"currentPosition": 17000}})
        expect(page.locator("[data-toggle]")).to_have_class(re.compile("is-playing"))
        expect(page.locator("[data-now]")).to_have_text("0:17")
        emit(frame, {"method": "error"})
        expect(page.locator("[data-frame] iframe")).to_have_count(0)
        expect(listen).not_to_be_visible()
        expect(page.locator("[data-noplayer]")).to_be_visible()
        expect(page.locator("[data-links] a").first).to_be_visible()
    finally:
        page.close()


def iframe_reload(context):
    """A fresh SoundCloud document must receive its own event subscriptions."""
    page, frame, _ = start(context, "sc")
    try:
        emit(frame, {"method": "ready"})
        event_subscribed = "() => commands.some(x => x.method === 'addEventListener' && x.value === 'playProgress')"
        frame.wait_for_function(event_subscribed)
        emit(frame, {"method": "playProgress", "value": {"currentPosition": 14000}})
        expect(page.locator("[data-now]")).to_have_text("0:14")
        with frame.expect_navigation(wait_until="load"):
            frame.evaluate("location.reload()")
        frame.wait_for_function("() => Array.isArray(window.commands)")
        emit(frame, {"method": "ready"})
        frame.wait_for_function(event_subscribed)
        toggle = page.locator("[data-toggle]")
        expect(toggle).not_to_have_class(re.compile("is-playing"))
        emit(frame, {"method": "playProgress", "value": {"currentPosition": 2000}})
        expect(toggle).to_have_class(re.compile("is-playing"))
        expect(page.locator("[data-now]")).to_have_text("0:02")
    finally:
        page.close()

    page, frame, _ = start(context, "yt")
    try:
        emit(frame, {"event": "infoDelivery", "info": {"currentTime": 23, "playerState": 1}})
        expect(page.locator("[data-now]")).to_have_text("0:23")
        with frame.expect_navigation(wait_until="load"):
            frame.evaluate("location.reload()")
        frame.wait_for_function("() => Array.isArray(window.commands)")
        emit(frame, {"event": "onReady"})
        expect(page.locator("[data-toggle]")).not_to_have_class(re.compile("is-playing"))
        expect(page.locator("[data-now]")).to_have_text("0:00")
        emit(frame, {"event": "infoDelivery", "info": {"currentTime": 4, "playerState": 1}})
        expect(page.locator("[data-now]")).to_have_text("0:04")
        assert frame.evaluate("() => !commands.some(x => ['seekTo','playVideo'].includes(x.func))")
    finally:
        page.close()


def bounded_progress(context):
    page, frame, _ = start(context, "yt")
    try:
        # Last confirmed provider position; no subsequent messages for ten seconds.
        emit(frame, {"event": "infoDelivery", "info": {"playerState": 1, "currentTime": 12}})
        expect(page.locator("[data-now]")).to_have_text("0:12")
        page.clock.run_for(10100)
        held = page.locator("[data-now]").inner_text()
        assert held == "0:15", f"unconfirmed UI position: {held}"
        emit(frame, {"event": "infoDelivery", "info": {"currentTime": 30}})
        expect(page.locator("[data-now]")).to_have_text("0:30")
        assert frame.evaluate("() => !commands.some(x => ['seekTo','playVideo'].includes(x.func))")
        # A provider update during a seek preview must not override what the user is dragging.
        seek = page.locator("[data-seek]")
        seek.evaluate("(el) => { el.value = 60; el.dispatchEvent(new Event('input', { bubbles: true })); }")
        expect(page.locator("[data-now]")).to_have_text("1:00")
        emit(frame, {"event": "infoDelivery", "info": {"currentTime": 31}})
        page.clock.run_for(200)
        expect(page.locator("[data-now]")).to_have_text("1:00")
        seek.dispatch_event("change")
        frame.wait_for_function("() => commands.some(x => x.func === 'seekTo' && x.args[0] === 60)")

    finally:
        page.close()


def state_sequences(context):
    page, frame, _ = start(context, "yt")
    try:
        # Pin the seed so a failing state order and all simulated delays can be replayed.
        rng = random.Random(2179)
        states = [0, 1, 2, 3] * 4
        rng.shuffle(states)
        for i, state in enumerate(states):
            sample = 4 + 5 * i  # distinct anchors detect stale/missing provider callbacks
            emit(frame, {"event": "infoDelivery", "info": {"currentTime": sample, "playerState": state}})
            clock = page.locator("[data-now]")
            displayed = lambda t: f"{t // 60}:{t % 60:02}"
            expect(clock).to_have_text(displayed(sample))
            page.clock.run_for(rng.choice((1100, 2000, 3200)))
            if state != 1:
                expect(clock).to_have_text(displayed(sample))
            else:
                assert clock.inner_text() in {displayed(sample + x) for x in (1, 2, 3)}
            expect(page.locator("iframe")).to_have_count(1)
        assert not frame.evaluate("() => commands.some(x => ['playVideo','seekTo','pauseVideo'].includes(x.func))")
    finally:
        page.close()


def debug_export(context):
    page, frame, _ = start(context, "yt", debug=True)
    try:
        emit(frame, {"event":"infoDelivery", "info":{"currentTime":3, "playerState":1}})
        expect(page.locator("[data-now]")).to_have_text("0:03")
        # No clipboard permission in this HTTP test origin: a selectable JSON fallback is required.
        page.locator("[data-preview-debug-copy]").click()
        output = page.locator("[data-preview-debug-output]")
        expect(output).to_be_visible()
        data = json.loads(output.input_value())
        assert set(data) == {"schema", "provider", "events"} and data["schema"] == 1 and data["provider"] == "yt"
        assert 1 <= len(data["events"]) <= 64
        assert all(set(event) == {"ms", "phase", "positionMs"} for event in data["events"])
        assert [x["phase"] for x in data["events"]][:1] == ["connecting"]
        assert any(x["phase"] == "playing" for x in data["events"])
    finally:
        page.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        engine = os.getenv("SONAR_BROWSER", "chromium")
        options = {"executable_path": os.environ["SONAR_CHROMIUM"]} if engine == "chromium" and os.getenv("SONAR_CHROMIUM") else {}
        browser = getattr(pw, engine).launch(headless=True, **options)
        try:
            context = browser.new_context()
            context.route("**/*", fulfill)
            failures = []
            for test in (youtube, timeout_retry, soundcloud, iframe_reload, bounded_progress, state_sequences, debug_export):
                try:
                    test(context)
                except Exception as exc:
                    # Run the rest as well so a baseline comparison lists distinct failing paths.
                    failures.append(test.__name__)
                    print(f"{engine}: {test.__name__} FAILED: {str(exc)[:400]}", flush=True)
                else:
                    print(f"{engine}: {test.__name__} OK", flush=True)
            context.close()
            assert not failures, "failed: " + ", ".join(failures)
        finally:
            browser.close()
