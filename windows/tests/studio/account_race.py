"""TRIAL13. Экран поиска, импорт и записи на границе IPC при смене владельца."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != '127.0.0.1':
    raise ValueError('нужен локальный стенд')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce", has_touch=True)
    page.set_default_timeout(25000)
    page.set_default_navigation_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    def load(mode=''):
        page.goto(base+'/tests/studio/search.html?'+mode,wait_until='domcontentloaded')
        field=page.locator('header input').first
        field.wait_for()
        return field

    def until(condition):
        for _ in range(180):
            if page.evaluate(condition):
                return
            page.wait_for_timeout(50)
        raise AssertionError(condition)

    for first in ('import', 'search'):
        field = load('switch')
        page.evaluate('audit.begin()')
        field.fill('медленно')
        until('audit.pending')
        page.evaluate('audit.nextOwner()')
        until("audit.current === 'Импорт B'")
        field.fill('дорога')
        page.get_by_text('Дорога 1', exact=True).first.wait_for()
        for command in (['complete', 'release'] if first == 'import' else ['release', 'complete']):
            page.evaluate(f'audit.{command}()')
            page.evaluate('() => new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))')
            assert page.evaluate("audit.current === 'Импорт B'")
            assert page.get_by_text('Дорога 1', exact=True).first.is_visible()
            assert 'Поздняя запись' not in page.locator('body').inner_text()
            writes = page.evaluate('audit.writes')
            assert 'Импорт B' in str(writes), writes
            assert all(row[0] == 'B' for row in writes), writes
            assert 'Импорт A' not in str(writes) and 'Поздняя запись' not in str(writes)
        page.screenshot(path=out/f'{first}.png')
        print(first, 'OK', len(writes))
    assert not errors, errors
    browser.close()
