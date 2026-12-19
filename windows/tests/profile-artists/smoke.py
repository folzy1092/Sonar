"""Mounted friend profile and search, with local fixtures for all account and artist data."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173/tests/profile-artists/smoke.html')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761}, reduced_motion='reduce')
    errors = []
    pics = []
    page.on('pageerror', lambda e: errors.append(str(e)))

    def serve_pic(route):
        pics.append(route.request.url)
        if 'broken' in route.request.url:
            return route.fulfill(status=404, body='')
        return route.fulfill(content_type='image/svg+xml', body='<svg xmlns="http://www.w3.org/2000/svg" width="40" height="40"><rect width="40" height="40" fill="blue"/></svg>')

    page.route('https://fixture.invalid/**', serve_pic)
    page.goto(url)
    top = page.locator('section').filter(has=page.get_by_role('heading', name='Чаще всего слушает'))
    common = page.locator('.taste .col').filter(has=page.get_by_role('heading', name='Общие исполнители'))
    expect(page.locator('.hero .ava img')).to_have_attribute('src', 'https://fixture.invalid/friend.svg')
    expect(page.locator('.taste [title="Viewer"] img')).to_have_attribute('src', 'https://fixture.invalid/viewer.svg')
    expect(common.get_by_role('button', name='Confirmed').locator('img')).to_have_attribute('src', 'https://fixture.invalid/artist.svg')
    expect(top.get_by_role('button', name='Unknown').locator('img')).to_have_attribute('src', 'https://fixture.invalid/cover.svg')
    expect(top.get_by_role('button', name='Mislabelled').locator('img')).to_have_attribute('src', 'https://fixture.invalid/fallback.svg')
    expect(top.get_by_role('button', name='Fallback').locator('img')).to_have_attribute('src', 'https://fixture.invalid/backup.svg')
    expect(page.get_by_role('button', name='Other')).to_have_text('O')
    assert not any('not-default' in p for p in pics)
    assert page.evaluate('fixture.searchCalls()') == 0
    common.get_by_role('button', name='Confirmed').press('Enter')
    expect(page.get_by_text('artist: sca:42')).to_be_visible()
    page.evaluate("fixture.router.back(); fixture.search.source = 'ym'")
    top.get_by_role('button', name='Mislabelled').click()
    assert page.get_by_role('button', name='Артисты', exact=True).evaluate("el => el.classList.contains('on')")
    assert page.evaluate("fixture.router.page === 'search' && fixture.search.source === 'all' && fixture.search.query === 'Mislabelled'")
    page.evaluate('fixture.router.back(); fixture.offline.on = true')
    expect(top.get_by_role('button', name='Unknown')).to_be_disabled()
    expect(top.get_by_role('button', name='Confirmed')).to_be_enabled()
    pics.clear()
    page.evaluate("fixture.router.go('user', 'slow')")
    page.wait_for_function('fixture.pending()')
    page.evaluate("fixture.router.go('user', 'new')")
    expect(page.get_by_role('heading', name='new', exact=True)).to_be_visible()
    page.evaluate('fixture.release()')
    expect(page.get_by_role('heading', name='new', exact=True)).to_be_visible()
    expect(page.get_by_role('heading', name='slow', exact=True)).to_have_count(0)
    assert not pics, pics
    assert not errors, errors
    browser.close()
    print('PASS: real friend profile and artist search, photos and fallbacks, direct refs, offline and stale responses')
