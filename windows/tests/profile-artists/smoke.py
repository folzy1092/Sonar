"""Mounted friend profile and search. Local, synthetic artist data; no real service or account."""
import os
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173/tests/profile-artists/smoke.html')
assert urlsplit(url).hostname in ('127.0.0.1','localhost','::1')
origin = urlsplit(url).scheme+'://'+urlsplit(url).netloc

expect.set_options(timeout=30000)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761}, reduced_motion='reduce')
    page.set_default_timeout(30000)
    errors = []
    pics = []
    page.on('pageerror', lambda e: (errors.append(str(e)),print('PAGE ERROR:', e,flush=True)))

    def serve_pic(route):
        address=route.request.url
        pics.append(address)
        headers={'Cache-Control':'no-store'}
        if 'broken' in address:
            return route.fulfill(status=404, body='', headers=headers)
        if 'flaky' in address and sum('flaky' in p for p in pics)==1:
            return route.fulfill(status=503, body='', headers=headers)
        return route.fulfill(content_type='image/svg+xml', headers=headers, body='<svg xmlns="http://www.w3.org/2000/svg" width="40" height="40"><rect width="40" height="40" fill="blue"/></svg>')

    page.route('**/*',lambda route: serve_pic(route) if route.request.url.startswith('https://fixture.invalid/')
               else route.continue_() if route.request.url.startswith(origin+'/') else route.abort())
    page.goto(url,wait_until='commit',timeout=90000)
    page.wait_for_function('!!window.fixture',timeout=90000)
    top = page.locator('section').filter(has=page.get_by_role('heading', name='Чаще всего слушает'))
    common = page.locator('.taste .col').filter(has=page.get_by_role('heading', name='Общие исполнители'))
    expect(page.locator('.hero .ava img')).to_have_attribute('src', 'https://fixture.invalid/friend.svg')
    expect(page.locator('.taste [title="Viewer"] img')).to_have_attribute('src', 'https://fixture.invalid/viewer.svg')
    for card in common.get_by_role('button').all():
        card.scroll_into_view_if_needed()
    for name,file in [('Confirmed','artist'),('Retry','flaky'),('Header','header'),('Cached','cached'),('DirectYT','yt'),('DirectSP','sp')]:
        img=common.get_by_role('button',name=name,exact=True).locator('img[data-avatar-source=primary]')
        expect(img).to_have_attribute('src','https://fixture.invalid/'+file+'.svg')
        page.wait_for_function('el=>el.complete&&el.naturalWidth>0',arg=img.element_handle())
    count = common.locator('img[data-avatar-source=primary]').evaluate_all('(imgs)=>imgs.filter(i=>i.complete&&i.naturalWidth>0).length')
    assert count==6,count
    assert common.get_by_role('button').count()==8
    for name,file in [('Unknown','cover'),('Mislabelled','fallback'),('Fallback','backup')]:
        expect(top.get_by_role('button', name=name).locator('img[data-avatar-source=fallback]')).to_have_attribute('src', 'https://fixture.invalid/'+file+'.svg')
    expect(page.get_by_role('button', name='Other')).to_have_text('O')
    assert not any('not-default' in p or 'wrong' in p for p in pics)
    calls=page.evaluate('fixture.headerCalls()')
    assert sum(c['ref']=='sca:44' and c['local'] for c in calls)==1,calls
    assert sum(c['ref']=='sca:44' and not c['local'] for c in calls)==2,calls
    assert sum(c['ref']=='yma:45' and c['local'] for c in calls)==1,calls
    assert not any(c['ref']=='sca:66' or c['ref']=='yma:45' and not c['local'] for c in calls),calls
    assert page.evaluate('fixture.searchCalls()') == 0
    common.get_by_role('button', name='Confirmed').press('Enter')
    expect(page.get_by_text('artist: sca:42')).to_be_visible()
    page.evaluate("fixture.router.back(); fixture.search.source = 'ym'")
    top.get_by_role('button', name='Mislabelled').click()
    assert page.get_by_role('button', name='Артисты', exact=True).evaluate("el => el.classList.contains('on')")
    assert page.evaluate("fixture.router.page === 'search' && fixture.search.source === 'all' && fixture.search.query === 'Mislabelled'")
    page.evaluate('fixture.router.back()')
    page.evaluate("fixture.router.go('user', 'slow')")
    page.wait_for_function('fixture.pending()')
    page.evaluate("fixture.router.go('user', 'new')")
    expect(page.get_by_role('heading', name='new', exact=True)).to_be_visible()
    page.evaluate('fixture.release()')
    expect(page.get_by_role('heading', name='new', exact=True)).to_be_visible()
    expect(page.get_by_role('heading', name='slow', exact=True)).to_have_count(0)
    # Profile route cannot query the server offline. The standalone real tiles are cache-only.
    page.evaluate('fixture.offline.on = true')
    expect(page.get_by_role('heading', name='Офлайн-режим')).to_be_visible()
    n=page.evaluate('fixture.profiles()')
    remote=page.evaluate('fixture.headerCalls().filter(x=>!x.local).length')
    pics.clear()
    page.evaluate("fixture.router.go('user','offline-peer')")
    page.evaluate("fixture.router.go('home')")
    sample=page.locator('[data-offline-sample]')
    expect(sample.get_by_role('button', name='Unknown')).to_be_disabled()
    expect(sample.get_by_role('button', name='Confirmed')).to_be_enabled()
    page.wait_for_timeout(600)
    assert page.evaluate('fixture.profiles()')==n
    assert page.evaluate('fixture.headerCalls().filter(x=>!x.local).length')==remote
    assert not pics,pics
    assert not errors,errors
    browser.close()
    print('PASS: 6/8 loaded verified portraits, cover/placeholder separate, metadata retry+dedup, explicit routes and offline/stale guards')
