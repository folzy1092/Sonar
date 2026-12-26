"""Приватный сеанс на настоящем экране ПК. Без сети и реальной учётной записи."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274').rstrip('/')
assert urlsplit(base).hostname in {'127.0.0.1', 'localhost', '::1'}
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(reduced_motion='reduce')
    page.set_default_timeout(60000)
    errors = []
    page.on('pageerror', lambda e: (errors.append(str(e)), print(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/privacy.html', wait_until='commit')
    page.wait_for_function('!!window.check')
    group = page.locator('main section').first
    switch = group.get_by_role('switch')
    for lang in ('ru', 'en', 'uk', 'es', 'de', 'pl'):
        for width, size in ((360,16), (780,20), (320,32)):
            page.set_viewport_size({'width':width,'height':910})
            page.evaluate('([l,s])=>check.language(l,s)', [lang,size])
            label = switch.locator('b').inner_text()
            assert (lang == 'ru') == (label == 'Скрывать прослушивание'), (lang, label)
            expect(switch).to_have_attribute('aria-checked','false')
            switch.focus()
            page.keyboard.press('Space')
            expect(switch).to_have_attribute('aria-checked','true')
            assert page.evaluate('check.active()')
            page.evaluate('window.scrollTo(0,0)')
            page.screenshot(path=out/f'{lang}-{width}.png')
            assert group.evaluate('g=>g.scrollWidth<=g.clientWidth+1 && g.getBoundingClientRect().right<=innerWidth'), (lang, width)
            assert switch.locator('.switch').evaluate('el=>el.getBoundingClientRect().right<=innerWidth')
            page.evaluate('check.change(false)')
            expect(switch).to_have_attribute('aria-checked','true')
            page.evaluate('check.change(true)')
            expect(switch).to_have_attribute('aria-checked','false')
            assert page.evaluate('!check.active() && !check.writes.length'), page.evaluate('check.writes')
        print(lang, label)
    switch.click()
    expect(switch).to_have_attribute('aria-checked','true')
    page.reload(wait_until='commit')
    expect(switch).to_have_attribute('aria-checked','false')
    assert not errors, errors
    browser.close()
