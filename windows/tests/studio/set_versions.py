"""G07. Снимок по вхождениям, ручные правки, отмена, смена источника и отказ записи."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != "127.0.0.1":
    raise ValueError("нужен локальный стенд")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce")
    page.set_default_timeout(16000)
    page.set_default_navigation_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    dialog = page.get_by_role("dialog")

    def load(params=""):
        page.goto(base+"/tests/studio/set.html?"+params, wait_until="domcontentloaded")
        trigger.click()
        dialog.wait_for()
        if 'wait' not in params:
            dialog.locator("li").first.wait_for()

    def shot(name):
        dialog.evaluate("async () => { await document.fonts.ready; await new Promise(requestAnimationFrame) }")
        page.screenshot(path=out/(name+".png"), animations="disabled")
        return dialog.locator("li").count()

    trigger = page.locator('button.tool.plain').filter(has=page.locator('.i-waveform')).first
    def button(text):
        return dialog.get_by_role('button', name=text, exact=True)

    def state():
        return page.evaluate("""() => {
          const b=audit.setBuilder
          return [b.rows.map(r=>r.track.item_id),[...b.pins],b.energy,b.minutes,b.curve,audit.snapshot()]
        }""")

    def history():
        dialog.locator(".versions").click()
        dialog.locator(".versions-list").wait_for()

    def restore():
        dialog.locator('section').first.get_by_role('button').click()
        button("Восстановить версию").first.click()
        dialog.locator("ol").wait_for()

    load("n=9&dupes&energy&queue")
    dialog.locator('.pin').nth(3).click()
    page.evaluate("audit.setBuilder.adjust([15,85,50])")
    saved = state()
    writes = page.evaluate("audit.calls.writes")
    shot("after")
    history()
    button("Сохранить версию").click()
    dialog.locator("summary").first.click()
    assert dialog.locator(".point").count() == 9
    assert dialog.locator(".point span").count() == 8
    assert all('→' in t for t in dialog.locator(".point span").all_text_contents())
    shot("points")
    button("Назад").click()
    page.evaluate("audit.setBuilder.adjust([80,50,20])")
    draft = state()
    assert draft != saved
    history()
    restore()
    assert state() == saved
    history()
    assert 'До восстановления' in dialog.locator('section').first.inner_text()
    restore()
    assert state() == draft
    after = page.evaluate("audit.calls.writes")
    assert writes == after, (writes, after)
    assert not page.evaluate('audit.calls.plays.length')
    load("n=9&dupes&energy&queue")
    history()
    assert dialog.locator('section').count() == 3
    page.evaluate("() => { Storage.prototype.setItem=()=>{throw new Error('quota')} }")
    before = state()
    dialog.locator('section').first.get_by_role('button').click()
    button("Восстановить версию").first.click()
    dialog.get_by_text('Не удалось восстановить версию').wait_for()
    assert state() == before
    page.set_viewport_size({'width':320,'height':640})
    load("n=9&dupes&energy&queue&lang=de")
    page.evaluate("audit.setBuilder.open.tracks[2].item_id='new'")
    history()
    assert dialog.locator('section button').count() == 0
    assert dialog.locator('section').count() == 3
    assert dialog.evaluate('e=>e.scrollWidth<=e.clientWidth+1')
    shot("changed")
    page.evaluate("audit.account()")
    dialog.wait_for(state="hidden")
    assert not errors, errors
    print("G07: 9 slots, 8 points, restore, undo, reload, failed storage, changed item and account OK")
    browser.close()
