"""O04 · Настоящее Хранилище, синтетический IPC. Расчёт по SQLite проверяется в Rust."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=['--mute-audio'])
    page = browser.new_page(viewport={"width":1280,"height":720}, reduced_motion='reduce')
    page.set_default_timeout(7500)
    errors = []
    page.on('pageerror', lambda e: (errors.append(str(e)), print(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/travel.html?map', wait_until='domcontentloaded')
    page.wait_for_function("audit.refs?.join(',') === 'sc:1,sc:2'")
    expect(page.locator('.sum b')).to_have_text('14.0')
    boxes = page.locator('.pick input')
    expect(boxes.nth(0)).to_be_enabled()
    expect(boxes.nth(1)).to_be_disabled()
    expect(boxes.nth(2)).to_be_disabled()
    page.locator('.pick .item').first.click()
    clear = page.locator('.summary .clear')
    expect(clear).to_contain_text('2.0')
    page.screenshot(path=out/'summary.png')
    page.evaluate("""() => {
      audit.files.withAudioFile('ym:9',()=>new Promise(resolve=>audit.finish=resolve))
      audit.player.pos=1
    }""")
    page.wait_for_function("audit.refs?.join(',') === 'sc:2,sc:3,ym:9'")
    clear.click()
    page.wait_for_function('!!audit.cleared')
    assert page.evaluate('audit.cleared')=={'kind':'tracks','protectedRefs':['sc:2','sc:3','ym:9']}
    page.evaluate('audit.finish()')
    page.wait_for_function("audit.refs?.join(',') === 'sc:2,sc:3'")
    assert not errors, errors
    browser.close()
    print('O04 · 14 MB total, 2 MB reclaimable, protected refs updated before removal')
