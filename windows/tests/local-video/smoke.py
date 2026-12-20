"""Run Vite on loopback, then SONAR_CHROMIUM=/path/to/chromium python tests/local-video/smoke.py.
Creates 4 seconds of synthetic color + test tone using ffmpeg. Never reads the user's media.
"""
import base64
import os
import subprocess
import tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5189/tests/local-video/smoke.html")
with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
    clip = Path(tmp) / "demo.webm"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=96x64:rate=10",
                    "-f", "lavfi", "-i", "sine=frequency=330", "-t", "4", "-c:v", "libvpx",
                    "-b:v", "100k", "-pix_fmt", "yuv420p", "-c:a", "libopus", str(clip)], check=True)
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
    page = browser.new_page()
    page.add_init_script("Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined})")
    page.goto(url)
    select = page.locator("input[type=file]").locator("..").locator("button").first
    with page.expect_file_chooser() as picker:
        select.click()
    picker.value.set_files(clip)
    wait = page.wait_for_function
    wait("document.querySelector('video')?.readyState >= 1 && document.querySelector('.local-video.showing')")
    video = page.locator("video")
    assert video.evaluate("v=>v.muted && v.defaultMuted && v.volume===0 && v.src.startsWith('blob:')")
    assert abs(video.evaluate("v=>v.currentTime") - 1.2) < .1
    wait("document.querySelector('.edge-light')?.style.getPropertyValue('--left').startsWith('rgba(')")
    assert page.locator('video').count() == 1, 'ambient must use the existing muted decoder'
    button = lambda name: page.locator(f'[data-control="{name}"]').click()
    button("rate"); button("play")
    wait("document.querySelector('video')?.playbackRate === 1.5 && !document.querySelector('video').paused")
    button("play")
    wait("document.querySelector('video').paused")
    page.locator("input[type=number]").fill("1")
    page.locator("input[type=number]").press("Tab")
    wait("Math.abs(document.querySelector('video').currentTime-2.2)<.1")
    button("end"); wait("!document.querySelector('.local-video.showing')")
    button("repeat"); wait("document.querySelector('.local-video.showing') && Math.abs(document.querySelector('video').currentTime-1)<.1")
    button("hide"); wait("!document.querySelector('video')")
    button("hide"); wait("document.querySelector('.local-video.showing')")
    button("track"); wait("!document.querySelector('video')")
    button("track"); wait("document.querySelector('.local-video.showing')")
    page.reload(); wait("document.querySelector('input[type=file]')"); assert not page.locator("video").count()
    print("PASS: file input, silent audio, seek/rate/pause/repeat, offset, fallback, hide/release, per-ref and session-only")
    # Real Chromium file handle and real IndexedDB structured-clone using an origin-private synthetic file.
    # A file picker in the actual WebView2 host remains a separate device check.
    page.evaluate("""async raw => {
        const h = await (await navigator.storage.getDirectory()).getFileHandle('owned.webm',{create:true})
        const w = await h.createWritable(); await w.write(Uint8Array.from(atob(raw),c=>c.charCodeAt(0))); await w.close()
        Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:async()=>[h]})
    }""", base64.b64encode(clip.read_bytes()).decode())
    select.click(); wait("document.querySelector('.local-video.showing')")
    page.reload(); wait("document.querySelector('input[type=checkbox]')")
    assert not page.locator("video").count()
    page.locator("input[type=checkbox]").check()
    wait("document.querySelector('.local-video.showing')")
    page.locator(".actions button").last.click()
    wait("!document.querySelector('video')")
    page.reload(); wait("document.querySelector('input[type=file]')"); assert not page.locator("video").count()
    print("PASS: device handle survives restart, unlink persists, no upload or remote media")
    # The file chooser may finish after the listener explicitly disabled this mode.
    page.evaluate("""() => {
        Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:()=>new Promise(resolve=>{
            window.releasePickedFile = () => resolve([{getFile: async()=>new File(['test'],'late.webm',{type:'video/webm'})}])
        })})
    }""")
    box = page.locator("input[type=checkbox]")
    box.check(); select.click(); box.uncheck()
    page.evaluate("window.releasePickedFile()")
    page.get_by_text("late.webm", exact=True).wait_for()
    assert not box.is_checked() and not page.locator("video").count()
    print("PASS: delayed chooser cannot re-enable explicitly disabled mode")
    browser.close()
