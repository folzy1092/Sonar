"""R04. Изолированный диалог, тестовый источник и запись команд плеера."""
import os, sys
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':960,'height':640}, reduced_motion='reduce')
    page.set_default_timeout(6000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/moment.html', wait_until='commit')
    page.wait_for_function("window.momentCheck", timeout=30000)
    button = lambda label: page.get_by_role('button',name=label,exact=True)
    page.locator('textarea').fill('Послушай')
    button('Поделиться моментом').click()
    button('Отправить').click()
    assert page.evaluate('momentCheck.sent[0].text') == 'Послушай\nsonar://track/sc:42?at=62500&duration=180000'
    page.evaluate('momentCheck.show()')
    expect(page.locator('.msg p')).to_have_text('Послушай')
    button('Слушать с 1:02').click()
    page.wait_for_function('momentCheck.plays.length===1')
    assert page.evaluate('momentCheck.plays') == [['sc:42',62500]]
    page.evaluate('window.otherVersion=true')
    button('Слушать с 1:02').click()
    expect(button('Слушать с начала')).to_be_visible()
    assert page.evaluate('momentCheck.plays.length')==1
    page.screenshot(path=out/'version.png')
    button('Слушать с начала').click()
    page.wait_for_function('momentCheck.plays.length===2')
    assert page.evaluate('momentCheck.plays[1]') == ['sc:42',0]
    assert not errors, errors
    browser.close()
    print('R04 · 62500 ms, alternate source waits for explicit start OK')
