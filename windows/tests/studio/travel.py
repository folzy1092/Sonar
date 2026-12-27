"""O07 · Настоящее Хранилище, синтетический IPC. Расчёт по SQLite проверяется в Rust."""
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
    page.goto(base+'/tests/studio/travel.html', wait_until='domcontentloaded')
    button = lambda name: page.get_by_role('button', name=name, exact=True)
    pick = lambda name: page.get_by_role('switch', name=name).click()
    start = button('Выбрать плейлисты')
    download = button('Скачать')
    start.click()
    assert not page.get_by_text('Hidden').count() and not page.get_by_text('Glass').count()
    page.evaluate('audit.hold=true')
    pick('Alpine')
    page.wait_for_function('!!audit.release')
    pick('Lagoon')
    expect(download).to_be_enabled()
    page.evaluate('audit.release(); audit.hold=false')
    page.get_by_text('Оценка загрузки',exact=False).filter(has_text='15').wait_for()
    assert page.evaluate('audit.calls.every(c=>!c.stamp && c.scopeToken==="demo-A")')
    page.screenshot(path=out/'both.png')
    for lang in ('de','uk','es','pl','en','ru'):
        page.set_viewport_size({'width':420,'height':840})
        page.evaluate("l=>audit.settings.set('general.language',l)",lang)
        assert page.evaluate('document.querySelector(".dl").scrollWidth<=document.querySelector(".dl").clientWidth+1'),lang
    page.evaluate('audit.free=1')
    pick('Lagoon')
    expect(download).to_be_disabled()
    page.get_by_text('Не хватает места для загрузки').wait_for()
    page.evaluate('audit.free=2000000000; audit.changed=true')
    pick('Lagoon')
    download.click()
    button('Повторить').click()
    page.evaluate('audit.changed=false')
    pick('Lagoon')
    download.click()
    expect(start).to_be_visible()
    assert page.evaluate('audit.calls.filter(c=>c.stamp).map(c=>c.stamp)') == ['two','one']
    start.click()
    pick('Alpine')
    page.evaluate('audit.change()')
    expect(start).to_be_visible()
    assert not page.get_by_text('Alpine').count()
    assert not errors
    print('OK: O07, 6 languages, out-of-order estimates, space, stale plan, explicit confirm, account')
    browser.close()
