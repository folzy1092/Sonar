"""Локальные имена, Ctrl+K и переподключение. Все сервисы заменены локальными ответами."""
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

    field=load('edges')
    titles = page.locator('.list .row .title')
    for text, wanted in [('ё','Ё'), ('е','Ё'), ('еж','Ёж'), ('Ёж','Ёж'), ('С'*122,'С'*122)]:
        field.fill(text)
        page.wait_for_timeout(600)
        first = titles.first.inner_text() if titles.count() else None
        print('local', text[:4],len(text), 'first',first and first[:8], 'files',page.evaluate('audit.scans'))
        assert first == wanted
    assert page.evaluate('audit.scans') == 1
    field.fill('е')
    page.locator('[data-search-key="track:local:41"]').wait_for()
    page.screenshot(path=out/'single.png',animations='disabled')
    page.evaluate('audit.setOffline(true)')
    field.fill('север')
    page.locator('[data-search-key="track:local:44"]').wait_for()
    assert titles.first.inner_text() == 'Север' and titles.count() == 1
    print('exact title beyond 20, short and long, offline aliases ranked before merge')

    field=load('edges')
    field.fill('Маяк')
    page.wait_for_timeout(610)
    count=page.evaluate('audit.read.length')
    assert count > 0
    page.evaluate('audit.setOffline(true)')
    page.wait_for_timeout(200)
    page.evaluate('audit.setOffline(false)')
    page.wait_for_timeout(650)
    field.fill('Маяк ')
    page.wait_for_timeout(480)
    print('requests before and after', count, page.evaluate('audit.read.length'))
    assert page.evaluate('audit.read.length') == count
    field.press('Enter')
    page.wait_for_timeout(600)
    assert page.evaluate('audit.read.length') == count*2
    page.evaluate('audit.away();audit.setOffline(true);audit.setOffline(false)')
    page.get_by_role('button',name='Назад').click()
    page.wait_for_timeout(550)
    assert page.evaluate('audit.read.length') == count*2
    offset = page.evaluate('audit.read.length')
    page.get_by_role('radio',name='SoundCloud').click()
    page.wait_for_timeout(600)
    assert page.evaluate('start=>audit.read.slice(start)', offset).count(['search','Маяк','sc']) == 1
    print('reconnect including remount held until Enter or source selection')

    link='https://example.invalid/'
    field.fill(link+'A')
    save = page.get_by_role('button', name='В мои плейлисты', exact=True)
    save.click()
    field.fill(link+'B')
    page.get_by_text('B',exact=True).wait_for()
    print('card B enabled while A pending', save.is_enabled())
    assert save.is_enabled()
    save.click()
    page.evaluate('audit.finish("A")')
    page.wait_for_timeout(100)
    assert page.evaluate('audit.saved') == [] and save.is_disabled()
    page.evaluate('audit.setOffline(true)')
    save.wait_for(state='detached')
    page.evaluate('audit.finish("B");audit.setOffline(false)')
    page.wait_for_timeout(650)
    assert page.evaluate('audit.resolved') == ['A','B'] and page.evaluate('audit.saved') == []
    page.screenshot(path=out/'held-link.png',animations='disabled')
    field.press('Enter')
    save.click()
    page.evaluate('audit.finish("B")')
    page.wait_for_timeout(120)
    assert page.evaluate('audit.resolved') == ['A','B','B'] and page.evaluate('audit.saved') == ['scpl:B']
    print('superseded cards and offline replies ignored, same link explicitly retried once')

    field=load('edges')
    # T01. Сочетание не захватывает ввод, пока владелец печатает в поиске.
    field.focus()
    page.keyboard.press('Control+k')
    quick=page.get_by_role('combobox')
    assert field.evaluate('(el)=>document.activeElement===el') and not quick.count()
    field.blur()
    page.keyboard.press('Control+k')
    quick.fill('Север')
    hit=page.locator('[data-key="tracks:sc:76"] .title')
    hit.wait_for()
    assert hit.inner_text() == 'Север'
    page.evaluate('audit.setOffline(true)')
    local=page.locator('[data-key="tracks:local:44"] .title')
    local.wait_for()
    assert local.inner_text() == 'Север'
    page.evaluate('audit.setOffline(false)')
    page.wait_for_timeout(550)
    assert page.evaluate('audit.read.length') == 2 and hit.count() == 0
    page.screenshot(path=out/'quick.png',animations='disabled')
    page.get_by_role('option',name='Найти в сервисах',exact=False).click()
    hit.wait_for()
    assert page.evaluate('audit.read.length') == 4
    quick.fill(link+'K')
    page.evaluate('audit.setOffline(true)')
    page.wait_for_timeout(120)
    assert page.locator('[data-key=link]').count() == 0
    quick.press('Enter')
    assert page.evaluate('audit.resolved') == []
    page.evaluate('audit.setOffline(false)')
    page.wait_for_timeout(560)
    assert page.evaluate('audit.resolved') == []
    quick.press('Enter')
    save.wait_for()
    assert page.evaluate('audit.resolved') == ['K']
    print('Ctrl+K text and link with network toggles, no unsolicited calls')
    assert not errors, errors
    browser.close()
