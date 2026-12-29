"""L06. Колонка всего текста следует за временем Sonar, не отбирает ручную прокрутку."""
import os
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
    page.set_default_timeout(10000)
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/clip-reading.html',wait_until='commit')
    page.wait_for_function('window.showColumn && window.fixture?.settings.loaded',timeout=60000)
    page.evaluate('studio.setup()')
    page.wait_for_function("fixture.lyrics.ref===fixture.player.current.ref && fixture.lyrics.status!=='loading'")
    page.evaluate('showColumn()')
    column=page.locator('#column .full')
    expect(column).to_be_visible()
    column.focus()
    column.press('End')
    follow=page.locator('#column').get_by_role('button',name='К текущей строке',exact=True)
    expect(follow).to_have_count(0)
    page.wait_for_timeout(350)
    page.evaluate('fixture.player.positionMs=2000')
    expect(column.locator('.row.on')).to_have_text('Строка 1')
    assert column.evaluate('s=>s.scrollTop>100')
    page.wait_for_timeout(2700)
    expect(follow).to_have_count(0)
    page.wait_for_function("document.querySelector('#column .full').scrollTop<100")
    assert not errors,errors
    browser.close()
print('L06 ClipLines OK')
