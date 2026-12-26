"""Поиск, возврат и меню на синтетической библиотеке. Все сервисы заменены локальными ответами."""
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

    def check(text, first, picture=None):
        field.fill(text)
        page.locator('.list .row .title').first.wait_for()
        assert page.locator(".list .row .title").first.inner_text() == first
        if picture:
            page.screenshot(path=out/(picture+'.png'), animations='disabled')

    def wait_request(query, source=None):
        for _ in range(120):
            if any(op == 'search' and q == query and (source is None or src == source)
                   for op, q, src in page.evaluate('audit.read')):
                return
            page.wait_for_timeout(50)
        raise AssertionError('сервис не получил явный запрос')

    def slow_query(query='медленно'):
        initial = len(page.evaluate('audit.read'))
        field.fill(query)
        for _ in range(100):
            if page.evaluate('([offset, query]) => audit.read.slice(offset).some(([op, q]) => op === "search" && q === query)', [initial, query]):
                return
            page.wait_for_timeout(50)
        raise AssertionError('сервис не получил тестовый запрос')

    def menu():
        popup = page.get_by_role('menu', name='Меню трека')
        popup.wait_for()
        return popup

    field=load('offline')
    check('аврора', 'Аврора', 'exact')
    check('авроар', 'Аврора', 'typo')
    check('fdhjhf', 'Аврора')
    check('ghbdsn', 'Привіт')
    check('privit', 'Привіт')
    check('руддщ', 'Hello')
    assert page.evaluate('audit.read') == []
    print('offline 6/6, 0 provider calls')
    page.evaluate('audit.setOffline(false)')
    page.wait_for_timeout(630)
    assert page.evaluate('audit.read') == [], page.evaluate('audit.read')
    assert page.locator('.list .row .title').first.inner_text() == 'Hello'
    page.screenshot(path=out/'reconnect.png', animations='disabled')
    field.press('Enter')
    wait_request('руддщ')
    page.evaluate('audit.setOffline(true)')
    field.fill('авроар')
    page.evaluate('audit.away()')
    page.evaluate('audit.setOffline(false)')
    page.get_by_role('button',name='Назад').click()
    page.locator('.list .row .title').first.wait_for()
    page.wait_for_timeout(600)
    assert not any(q == 'авроар' for _,q,_ in page.evaluate('audit.read'))
    page.get_by_role('radio',name='SoundCloud').click()
    wait_request('авроар', 'sc')
    print('offline query held across reconnect and navigation until Enter or source selection')
    field=load('offline')
    field.fill('sonar://playlist/ABC1234')
    page.evaluate('audit.setOffline(false)')
    page.get_by_role('button',name='Найти в сервисах').wait_for()
    page.wait_for_timeout(500)
    assert page.evaluate('audit.read') == [] and field.is_visible()
    page.get_by_role('button',name='Найти в сервисах').click()
    page.get_by_role('button',name='Назад').wait_for()
    print('explicit action required to open offline link')
    field=load()
    check('serebro', 'serebro')
    page.locator('header .tail').get_by_text('Tab').wait_for()
    assert 'Серебро' in page.locator('header .tail').inner_text()
    assert all(q == 'serebro' for op, q, src in page.evaluate('audit.read'))
    page.screenshot(path=out/'hint.png', animations='disabled')
    field.press('Tab')
    assert field.input_value() == 'Серебро'
    page.get_by_text('Серебро', exact=True).first.wait_for()
    print('correction reached fixture only after explicit Tab')
    check('первый','первый','old')
    page.get_by_text('Старая карточка').wait_for()
    check('новый','новый','new')
    assert page.get_by_text('Старая карточка').count() == 0
    check('звезда','Звезда','ranked')
    slow_query()
    check('сейчас','сейчас')
    page.evaluate('audit.release()')
    assert page.get_by_text('Поздняя запись').count() == 0
    assert page.get_by_text('сейчас', exact=True).count() == 1
    print('old metadata and late tracks absent')
    slow_query('смена')
    page.locator('[role=radio][title="SoundCloud"]').click()
    page.get_by_text('Новый источник', exact=True).wait_for()
    page.evaluate('audit.release()')
    assert page.get_by_text('Старый источник').count() == 0
    print('late responses after switching sources ignored')
    check('артисты', 'артисты')
    tile=page.locator('[data-search-key="artist:sca:23"]')
    tile.focus()
    left=tile.evaluate('el=>el.parentNode.scrollLeft')
    assert left > 300
    tile.click()
    page.get_by_role('button', name='Назад').click()
    page.locator('[data-search-key="artist:sca:23"]:focus').wait_for()
    returned=tile.evaluate('el=>el.parentNode.scrollLeft')
    assert abs(returned-left) <= 1, (left, returned)
    print('artist shelf',left,'->',returned)
    page.screenshot(path=out/'shelf.png', animations='disabled')
    check('дорога', 'Дорога 1', 'list')
    page.get_by_role('button', name='Треки', exact=True).click()
    rows = page.locator('.list .row')
    assert rows.count() == 30
    field.press('ArrowDown')
    assert rows.first.evaluate('el=>document.activeElement===el')
    page.keyboard.press('ArrowUp')
    assert field.evaluate('el=>document.activeElement===el')
    row=rows.nth(18)
    row.focus()
    row.press('Shift+Enter')
    assert page.evaluate('audit.queue') == ['sc:19']
    assert page.evaluate('audit.play') == []
    row.press('Shift+F10')
    menu()
    assert page.evaluate('audit.trackMenu.target.track.ref') == 'sc:19'
    page.keyboard.press('Escape')
    page.get_by_role('menu').wait_for(state='detached')
    assert row.evaluate('el=>document.activeElement===el')
    field.focus()
    box=row.bounding_box()
    page.mouse.move(box['x']+box['width']*0.42, box['y']+box['height']*0.5)
    page.mouse.down()
    page.mouse.move(box['x']+box['width']*0.42, box['y']-25)
    page.wait_for_timeout(600)
    page.mouse.up()
    assert page.get_by_role('menu').count() == 0
    assert page.evaluate('audit.play') == []
    field.focus()
    page.mouse.move(box['x']+box['width']*0.42, box['y']+box['height']*0.5)
    page.mouse.down()
    menu()
    page.mouse.up()
    assert page.evaluate('audit.play') == []
    page.screenshot(path=out/'long-press.png', animations='disabled')
    menu().get_by_role('menuitem', name='В очередь', exact=True).click()
    page.get_by_role('menu').wait_for(state='detached')
    assert page.evaluate('audit.queue') == ['sc:19','sc:19']
    assert page.evaluate('audit.play') == []
    before = page.evaluate("document.querySelector('.scroll').scrollTop")
    row.get_by_role('link').click()
    page.get_by_role('button', name='Назад').click()
    rows.nth(18).wait_for()
    page.locator('[data-search-key="track:sc:19"]:focus').wait_for()
    top = page.evaluate("document.querySelector('.scroll').scrollTop")
    assert field.input_value() == 'дорога'
    assert page.locator('.chip.on').inner_text() == 'Треки'
    assert page.locator('[role=radio][aria-checked=true]').get_attribute('title') == 'SoundCloud'
    assert before > 600 and abs(top - before) <= 1, (before, top)
    print('back',before,'->',top, page.evaluate('document.activeElement.dataset.searchKey'), 'keyboard and long press queued without playback')
    page.screenshot(path=out/'returned.png', animations='disabled')
    page.keyboard.press('Enter')
    assert page.evaluate('audit.play') == ['sc:19']
    field.fill('')
    check('дорога', 'Дорога 1')
    assert page.evaluate("document.querySelector('.scroll').scrollTop") == 0
    assert field.evaluate('el=>document.activeElement===el')
    check('авроар', 'Аврора', 'provider-error')
    field.press('ArrowDown')
    page.keyboard.press('Shift+Enter')
    assert page.evaluate('audit.queue')[-1] == 'local:2'
    assert page.evaluate('audit.play') == ['sc:19']
    print('local typo result remained actionable during provider error')
    slow_query()
    page.evaluate('audit.account();audit.account();audit.release()')
    assert field.input_value() == ''
    assert rows.count() == 0
    check('дорога', 'Дорога 1')
    box = rows.first.bounding_box()
    touch = page.context.new_cdp_session(page)
    touch.send('Input.dispatchTouchEvent', {'type': 'touchStart', 'touchPoints': [
        {'x': box['x']+box['width']/2, 'y': box['y']+box['height']/2},
    ]})
    menu()
    touch.send('Input.dispatchTouchEvent', {'type': 'touchEnd', 'touchPoints': []})
    page.wait_for_timeout(400)
    assert page.evaluate('audit.play') == ['sc:19']
    assert page.evaluate('audit.trackMenu.target.track.ref') == 'sc:1'
    page.evaluate('audit.account()')
    page.get_by_role('menu').wait_for(state='detached')
    print('emulated touch hold did not start playback, session change closed menu')
    assert not errors, errors
    print('account reset, no browser errors')
    browser.close()
