"""TRIAL14. Запустить на изолированном Vite, передать путь к тестовому sonar_lib от cargo test --lib --no-run."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from urllib.parse import urlsplit, parse_qs
from playwright.sync_api import sync_playwright, expect

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("rust", type=Path)
parser.add_argument("out", type=Path)
args = parser.parse_args()
base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
assert urlsplit(base).hostname == "127.0.0.1" and urlsplit(base).scheme == "http"
args.out.mkdir(parents=True, exist_ok=True)
exe = args.rust.resolve()
assert exe.is_file() and exe.name.startswith("sonar_lib-")


def exercise(root, rust):
    def read(name):
        deadline = time.monotonic() + 15
        target = root / (name + ".json")
        while not target.exists():
            assert rust.poll() is None and time.monotonic() < deadline, name
            time.sleep(.04)
        return json.loads(target.read_text())

    def post(name, data, response):
        path = root / (name + ".json")
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data))
        tmp.rename(path)
        return read(response)

    start = read("start")
    media = f"http://127.0.0.1:{start['port']}/file?"
    errors, external, sources = [], [], []
    refs = [row['ref'] for row in start['tracks']]

    def route(request):
        url = request.request.url
        if url.startswith(media):
            ref = parse_qs(urlsplit(url).query)['ref'][0]
            sources.append(ref)
            if ref in refs + [start["current"]]:
                return request.continue_()
        elif url.startswith((base + "/", "blob:", "data:")):
            return request.continue_()
        external.append(urlsplit(url).hostname)
        request.abort()

    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),
            args=["--mute-audio", "--autoplay-policy=no-user-gesture-required", "--disable-background-networking"])
        page = browser.new_page(viewport={"width":1280,"height":900}, reduced_motion="reduce", service_workers="block")
        page.set_default_timeout(12000)
        page.route("**/*", route)
        page.on("pageerror", lambda e: (errors.append(str(e)), print(str(e), flush=True)))
        page.expose_function("downloadBatch", lambda rows: post("download", rows, "failure"))
        page.expose_function("clearAudio", lambda kept: post("clear", kept, "cleared"))
        page.expose_function("retryMissing", lambda: post("retry", True, "ready"))
        page.goto(base + "/tests/studio/layers.html", wait_until="commit")
        page.wait_for_function("window.layers && window.fixture?.settings.loaded && fixture.player.media", timeout=90000)
        run = page.evaluate
        run("async info=> (await import('/tests/studio/trial14.js')).start(info)", start)
        page.wait_for_function("p.playing && media.currentTime>0.1 && signal()>0.001")
        previous = run("media.currentTime")
        page.locator(".travel button").first.click()
        queue = page.locator(".queue .qline")
        expect(queue).to_contain_text("Не хватает места для загрузки")
        page.locator(".pick .item").first.click()
        clear = page.locator(".summary .clear")
        expect(clear).to_contain_text(str(round(start["usage"]["tracks_free"]/1024)))
        expect(page.locator(".dl .row small").first).to_contain_text("2 трека")
        page.wait_for_function("getComputedStyle(document.querySelector('.queue')).opacity==='1'")
        page.screenshot(path=args.out / "no_space.png")
        clear.click()
        expect(clear).to_be_disabled()
        queue.get_by_role("button", name="Повторить").click()
        page.wait_for_function("offline.on && offline.refs.size===4")
        assert run("p.media===media && !media.paused && p.playing && !p.error")
        assert run("media.currentTime") > previous and run("signal()") > 0.001
        run("build()")
        page.wait_for_function("!b.busy && b.done===3 && b.report?.ready===3")
        assert not run("b.report.missing.length")
        ordered = run("b.rows.map(r=>r.track.ref)")
        assert sorted(ordered) == refs
        run("b.play()")
        page.wait_for_function("p.context===layers.BUILT_SET && p.playing")
        timeline = []
        started = time.monotonic()
        while True:
            frame = run("""()=>({ref:p.current?.ref,pos:p.pos,ms:p.positionMs,error:p.error,
              played:p.setMap.played.length,phase:p.blend.phase,ended:p.ended,offline:offline.on,peak:signal()})""")
            assert frame['offline'] and ordered[frame['pos']] == frame['ref'], frame
            assert not errors and not external and not frame['error'], (errors, external, frame)
            assert time.monotonic() - started < 220
            if not timeline or timeline[-1]['pos'] != frame['pos'] or frame['ended']:
                print(frame, flush=True)
            timeline.append(frame)
            if frame['ended']:
                break
            page.wait_for_timeout(500)
        assert sorted(set(x['pos'] for x in timeline)) == [0, 1, 2] and frame['played'] == 2
        assert {x['pos'] for x in timeline if x['peak'] > .001} == {0,1,2}
        assert set(sources) == set(refs + [start['current']])
        browser.close()
    result = post("stop", True, "complete")
    assert result['estimated'] == result['freed'] and result['blocked'] == 0 and not external
    result.update(external=len(external), served=sources, timeline=timeline)
    (args.out / "trial14.json").write_text(json.dumps(result, indent=2))
    print("TRIAL14", {k:v for k,v in result.items() if k != 'timeline'})


with tempfile.TemporaryDirectory(prefix="sonar-win-trial14-") as tmp:
    env = dict(os.environ, SONAR_TRIAL14_CHILD="live", TMPDIR=tmp, TEMP=tmp, TMP=tmp)
    test = "downloads::trial14::download_retry_offline_set"
    child = subprocess.Popen([exe, "--exact", test, "--nocapture"], env=env, cwd=tmp)
    try:
        exercise(Path(tmp) / "trial14", child)
        assert child.wait(timeout=10) == 0
    finally:
        if child.poll() is None:
            child.terminate()
            child.wait(timeout=10)
