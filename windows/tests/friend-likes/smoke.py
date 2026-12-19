"""Browser smoke: real profile tile, likes playlist, track menus, and account scope. No server/network fixture data."""
import os
from playwright.sync_api import sync_playwright, expect

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-dev-shm-usage', '--disable-gpu'])
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761})
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5143/tests/friend-likes/fixture.html'))
    page.wait_for_function('!!window.fixture')
    card = page.get_by_role('button', name='Любимые Аня 3 трека')
    expect(page.get_by_text('Preview only')).to_have_count(0)
    card.click()
    expect(page.get_by_role('heading', name='Любимые @anya')).to_be_visible()
    expect(page.get_by_text('Track 2', exact=True)).to_be_visible()
    expect(page.get_by_text('Track 3', exact=True)).to_have_count(0)
    page.locator('.track-table .row').nth(1).click(button='right')
    assert page.evaluate('fixture.trackMenu.target?.track.ref') == 'sc:2'
    assert page.evaluate('!fixture.trackMenu.target.playlistId && !fixture.trackMenu.target.itemId')
    page.evaluate('fixture.trackMenu.close()')
    page.locator('.track-table .row').nth(1).click()
    page.wait_for_function('fixture.plays.length === 1')
    assert page.evaluate('fixture.plays[0]') == ['play', ['sc:1', 'sc:2', 'sc:3'], 1, 'profile-likes:anya']
    page.get_by_role('button', name='Перемешать').click()
    page.get_by_role('button', name='В очередь', exact=True).click()
    assert page.evaluate('fixture.plays.slice(1)') == [['shuffle', ['sc:1', 'sc:2', 'sc:3'], 'profile-likes:anya'], ['queue', ['sc:1', 'sc:2', 'sc:3']]]
    assert page.evaluate('fixture.requests') == [['viewer1', 'anya', 0], ['viewer1', 'anya', 2]]

    page.evaluate('fixture.router.back()')
    card.click()
    page.get_by_role('button', name='и ещё 1 трек').click()
    expect(page.get_by_text('Track 3', exact=True)).to_be_visible()
    page.locator('.track-table .row').nth(0).click(button='right')
    page.evaluate('''() => { fixture.router.back(); fixture.hold(); }''')
    card.click()
    page.wait_for_function('fixture.waiting')
    page.evaluate("fixture.denied.add('viewer2'); fixture.user('viewer2')")
    expect(page.get_by_text('Плейлист скрыт или удалён')).to_be_visible()
    page.evaluate('fixture.release()')
    expect(page.get_by_text('Track 1', exact=True)).to_have_count(0)
    expect(page.get_by_role('button', name='Слушать')).to_have_count(0)
    assert page.evaluate('fixture.trackMenu.target === null')
    assert not errors, errors
    browser.close()
