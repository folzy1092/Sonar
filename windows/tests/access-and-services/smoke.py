"""Local Vite only. No native IPC, sign-in, providers or changes to a real library."""
import os
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

base = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173')
url = base + '/tests/access-and-services/fixture.html'

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(viewport={'width': 950, 'height': 760}, locale='en-US')
    errors = []
    page.on('pageerror', lambda err: errors.append(str(err)))
    page.goto(url + '?services')
    cards = page.locator('.svc')
    expect(cards).to_have_count(4)
    yandex = cards.filter(has_text='Yandex Music')
    expect(yandex).to_contain_text('Could not verify Plus')
    expect(yandex.get_by_role('button')).to_have_count(1)
    expect(cards.nth(2).locator('.primary')).to_have_count(1)
    if os.getenv('SONAR_SHOTS'):
        page.screenshot(path=str(Path(os.environ['SONAR_SHOTS']) / 'svc-after.png'), animations='disabled')
    manage = yandex.get_by_role('button', name='Manage')
    manage.focus()
    page.keyboard.press('Enter')
    expect(manage).to_have_attribute('aria-expanded', 'true')
    expect(yandex.get_by_role('button', name='Disconnect')).to_be_visible()
    manage.click()
    page.locator('.run').click()
    expect(yandex).to_contain_text('Checking')
    page.evaluate("""finish([
      {service:'yandex',ok:true,stream:null,ms:150},
      {service:'soundcloud',ok:false,error:'HTTP 401',ms:50},
      {service:'spotify',ok:false,error:'HTTP 402',ms:70}
    ])""")
    expect(yandex).to_contain_text('stream not checked')
    expect(cards.nth(0).locator('.primary')).to_have_text('Sign in again')
    expect(cards.nth(3)).to_contain_text('HTTP 402')
    expect(cards.nth(3).locator('.primary')).to_have_count(0)
    page.evaluate('offline.on = true')
    expect(yandex).to_contain_text('No network')
    expect(page.locator('.cards')).to_have_attribute('inert', '')
    for width in [360, 1240, 1280, 1340, 1920]:
        page.set_viewport_size({'width': width, 'height': 720})
        assert cards.evaluate_all('els => els.every(el => el.scrollWidth <= el.clientWidth + 1)')
    print('PASS service states')
    page.goto(url + '?search')
    field = page.locator('input[type=text]')
    expect(field).to_be_focused()
    field.fill('onda andar')
    page.locator('.chip').nth(1).click()
    expect(page.locator('.row')).to_have_count(120)
    expect(page.locator('.row').nth(86)).to_contain_text('cachalot #87')
    page.locator('.chip').nth(2).click()
    expect(page.locator('.tile')).to_have_count(35)
    expect(page.locator('.tile').nth(23)).to_contain_text('Artist 24')
    field.fill('late')
    page.wait_for_function("typeof window.release === 'function'")
    field.fill('')
    page.evaluate('release()')
    page.evaluate('offline.on = true; requests.length = 0')
    field.fill('проверка')
    page.wait_for_timeout(650)
    assert page.evaluate('requests.length') == 0
    expect(page.locator('.row')).to_have_count(0)
    print('PASS search, loaded 87/120 and 24/35, offline, stale response')
    # Test only the branch at the screen boundary. Signed entitlements have separate unit tests.
    def qa(route):
        if 'actual=1' in route.request.url:
            return route.continue_()
        route.fulfill(content_type='text/javascript', body="""
            export * from '/src/lib/my-subscription.svelte.ts?actual=1'
            export const testFreeOn = () => true
        """)
    page.route(base + '/src/lib/my-subscription.svelte.ts*', qa)
    page.goto(url)
    expect(page.locator('.listen')).to_be_enabled()
    page.locator('.listen').click()
    page.get_by_role('button', name='Shuffle', exact=True).first.click()
    page.get_by_role('button', name='Add to queue', exact=True).first.click()
    assert page.evaluate('calls.length === 3 && calls.every(ids => ids.length === 500 && ids.at(-1) === "500")')
    query = page.locator('input[placeholder="Find"]')
    page.get_by_role('button', name='Select tracks', exact=True).click()
    page.locator('.sel .text').click()
    expect(page.locator('.sel .count')).to_contain_text('Over limit: 2')
    page.locator('.sel').get_by_role('button', name='Play', exact=True).click()
    assert page.evaluate('calls.pop().length') == 500
    page.locator('.sel .round').first.click()
    query.fill('Song 501')
    locked = page.locator('.restricted')
    expect(locked).to_contain_text('limit')
    expect(page.locator('.listen')).to_be_disabled()
    locked.dblclick()
    assert page.evaluate('calls.length') == 3
    page.evaluate('rows.shift(); library.version++')
    expect(locked).to_have_count(0)
    expect(page.locator('.listen')).to_be_enabled()
    page.locator('.listen').click()
    assert page.evaluate('calls.at(-1)') == ['501']
    query.fill('Song 502')
    locked.locator('button').last.click()
    remove = page.locator('.sel .danger')
    remove.click()
    remove.click()
    page.wait_for_function('rows.length === 500')
    assert page.evaluate('rows.at(-1).item_id') == '501'
    assert not errors, errors
    print('PASS playlist header, shuffle, queue, filter, duplicate, promotion, removal')
    browser.close()
