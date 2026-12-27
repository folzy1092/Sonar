"""K01. Порядок, видимость, локали и обновление полок без сброса прокрутки."""
import os, sys
from pathlib import Path
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=45000)
    page.evaluate("""async () => {
        studio.setup()
        window.liveHome=(await import('/src/pages/home-data.svelte.ts')).home
        window.pos=()=>document.querySelector('main > .scroll').scrollTop
    }""")
    open_menu = page.get_by_role('button',name='Разделы Главной',exact=True)
    open_menu.click()
    menu = page.locator('.home-sections')
    assert menu.locator('li').count()==8
    menu.screenshot(path=out/'order.png')
    move = menu.get_by_role('button',name='Выше · Свежие релизы')
    move.focus()
    for _ in range(2):
        page.keyboard.press('Enter')
    assert menu.locator('li').nth(2).get_attribute('data-id')=='releases'
    menu.locator('[data-id=mixes] [role=switch]').click()
    page.keyboard.press('Escape')
    assert open_menu.evaluate('b=>b===document.activeElement')
    assert not page.locator('section.block.lead').is_visible()
    page.screenshot(path=out/'hidden.png')
    open_menu.click()
    menu.locator('[data-id=mixes] [role=switch]').click()
    assert menu.locator('li').nth(2).get_attribute('data-id')=='releases'
    for lang in ['en','uk','es','de','pl','ru']:
        page.evaluate("l=>fixture.settings.set('general.language',l)",lang)
        page.wait_for_timeout(170)
        assert menu.evaluate("m=>[...m.querySelectorAll('li')].every(e=>e.scrollWidth<=e.clientWidth+1)")
    page.keyboard.press('Escape')
    lead=page.locator('section.block.lead')
    lead.scroll_into_view_if_needed()
    page.evaluate("document.querySelector('section.block.lead').scrollIntoView({block:'start'})")
    page.wait_for_timeout(450)
    before=page.evaluate('pos()')
    assert before>100,page.evaluate("[...document.querySelectorAll('.scroll')].map(n=>[n.className,n.scrollTop,n.clientHeight,n.scrollHeight])")
    top=lead.bounding_box()['y']
    page.evaluate("liveHome.releases = [...liveHome.releases].reverse()")
    page.wait_for_timeout(400)
    assert abs(top-lead.bounding_box()['y'])<2
    assert abs(page.evaluate('pos()')-before)<2
    page.evaluate("liveHome.releases=[]")
    page.wait_for_timeout(400)
    assert abs(top-lead.bounding_box()['y'])<3,(top,lead.bounding_box()['y'])
    open_menu.click()
    menu.get_by_role('button', name='Вернуть по умолчанию').click()
    assert menu.locator('li').nth(2).get_attribute('data-id')=='mixes'
    assert not menu.locator('[aria-checked=false]').count()
    assert not errors,errors
    print('K01 · reorder, hide, show, locales, anchor after shelf resize, reset OK')
    browser.close()
