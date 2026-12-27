"""Доступность записи в меню на синтетической библиотеке. Все сервисы заменены локальными ответами."""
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
    page.set_default_timeout(6000)
    page.set_default_navigation_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    def load(mode=''):
        page.goto(base+'/tests/studio/search.html?'+mode,wait_until='domcontentloaded')
        field=page.locator('header input').first
        field.wait_for()
        return field

    field=load('storage')
    field.fill('дорога')
    page.get_by_role('button', name='Треки', exact=True).click()
    rows = page.locator('.list .row')
    menu = page.get_by_role('menu', name='Меню трека')
    def show(i):
        rows.nth(i).press('Shift+F10')
        menu.wait_for()
        assert page.evaluate('audit.trackMenu.target.track.ref') == f'sc:{i+1}'
    def close():
        page.keyboard.press('Escape')
        menu.wait_for(state='detached')
    for i,label in enumerate(['Скачано','Временный кэш','Подготовлено для сведения','Только онлайн']):
        show(i)
        menu.get_by_text(label, exact=True).wait_for()
        assert page.evaluate('ref => audit.downloads.stateOf(ref)', f'sc:{i+1}') == ('done' if i==0 else None)
        page.screenshot(path=out/f'status-{i}.png')
        close()
    show(4)
    close()
    show(2)
    page.evaluate('audit.release()')
    page.wait_for_timeout(100)
    menu.get_by_text('Подготовлено для сведения', exact=True).wait_for()
    assert page.evaluate("audit.downloads.stateOf('sc:5')") is None
    assert not errors, errors
    print('4 статуса, пропавший файл и запоздалый ответ после смены трека')
    browser.close()
