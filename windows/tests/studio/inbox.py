"""K03/R07. Синтетические события и релизы, без внешней сети."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce', has_touch=True)
    page.set_default_timeout(10000)
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    button = lambda name:page.get_by_role('button',name=name,exact=True).first
    try:
        page.goto(base+'/tests/studio/inbox.html',wait_until='commit')
        button('Новинки').wait_for(timeout=50000)
        assert page.evaluate('bellState()') == [2,2]
        assert page.locator('li.event').count()==2
        subject = page.get_by_role('button',name='Полдень — Север').last
        def unavailable(name):
            before = page.evaluate('lookups')
            page.evaluate('clearNotice()')
            button(name).click()
            page.wait_for_function("inviteState()[2]!==null")
            assert page.evaluate('lookups')==before+1
            assert page.evaluate('inviteState()')==[0,1,'Объект больше недоступен']
        unavailable('Играть следом')
        unavailable('В очередь')
        subject.click()
        page.get_by_role('status').filter(has_text='Объект больше недоступен').wait_for()
        button('Назад').click()
        assert subject.evaluate('e=>e===document.activeElement')
        assert page.locator('li.event').count()==2
        unavailable('Играть следом')
        unavailable('В очередь')
        page.screenshot(path=out/'events.png')
        button('Новинки').click()
        assert page.evaluate('bellState()')==[2,2]
        button('Непросмотренные').click()
        button('Только треки').click()
        assert page.locator('.entry').count()==1
        page.screenshot(path=out/'track.png')
        button('Отметить все просмотренными').click()
        assert page.evaluate('bellState()')==[2,1]
        button('Только треки').click()
        assert page.locator('.entry').count()==1
        button('Отметить просмотренным · Утро').click()
        assert page.evaluate('bellState()')==[2,0]
        page.keyboard.press('Escape')
        page.evaluate('switchId()')
        page.locator('li.event').first.wait_for(state='detached')
        button('В очередь').wait_for(state='detached')
        page.evaluate('newRows()')
        button('В очередь').wait_for()
        assert page.locator('li.event').count()==2
        page.evaluate('newSession()')
        page.locator('li.event').first.wait_for(state='detached')
        button('В очередь').wait_for(state='detached')
        assert not errors, errors
        print('R07 unavailable → return, same name → id/session change, K03 duplicate → filter → 2/1/0 OK')
    finally:
        print(errors)
        browser.close()
