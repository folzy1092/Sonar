"""Два сохранения одной подборки с возвратом в аккаунт. Только тестовый транспорт."""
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
    page.goto(base+'/tests/studio/mix-save.html', wait_until='commit')
    page.wait_for_function('!!window.check')
    save = page.get_by_role('button',name='В мои плейлисты',exact=True)
    for first, second in [('a','b'),('b','a')]:
        expect(save).to_be_enabled()
        save.click()
        expect(save).to_be_disabled()
        page.evaluate('who=>check.change(who)',second)
        expect(save).to_be_enabled()
    save.click()
    expect(save).to_be_disabled()
    assert page.evaluate('check.owners()') == ['a','b','a']
    page.evaluate('check.finish(0)')
    page.evaluate('check.finish(1, false)')
    expect(save).to_be_disabled()
    assert page.evaluate('check.owners()') == ['a','b','a']
    page.evaluate('check.finish(2, false)')
    expect(save).to_be_enabled()
    save.click()
    page.evaluate('check.finish(3)')
    expect(page.get_by_role('button',name='Убрать из моих плейлистов',exact=True)).to_be_enabled()
    print(page.evaluate('check.owners()'))
    page.screenshot(path=out/'saved.png')
    assert not errors, errors
    browser.close()
