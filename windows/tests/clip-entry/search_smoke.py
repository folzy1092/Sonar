"""Exercise the full-player clip chooser with controlled metadata and a recorded OS browser opener."""
import os
from playwright.sync_api import sync_playwright, expect

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187/tests/clip-entry/smoke.html')
VIDEO = 'sFG_1BkjmTw'


def start(page, reason='empty'):
    page.goto(URL, wait_until='domcontentloaded')
    page.wait_for_function('!!window.fixture')
    page.evaluate("""async reason => {
      const {api} = await import('/src/lib/api.ts')
      Object.assign(fixture, { queries: [], resolveOld: null })
      const result = title => ({items:[{id:'sFG_1BkjmTw', title, channel:'Fixture YouTube',
        duration_s:80, category:'10', embeddable:true, syndicated:true}]})
      api.clipSearch = async title => {
        fixture.queries.push(title)
        if (reason !== 'empty') throw Error(reason)
        if (title==='Hold old') return new Promise(resolve => fixture.resolveOld=()=>resolve(result(title)))
        return ['OBLADAET KENNY', 'XXXTENTACION Everybody Dies In Their Nightmares'].includes(title) ? result(title) : {items:[]}
      }
    }""", reason)
    page.get_by_title('Клипы', exact=True).click()
    return page


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--disable-webgl'])
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761})
    page.set_default_timeout(10000)
    page.route('https://**', lambda route: route.abort())
    page.route('https://www.youtube-nocookie.com/embed/**', lambda route: route.fulfill(content_type='text/html', body='Local iframe fixture'))
    page.add_init_script('try { localStorage.clear() } catch {}')
    for reason in ('clip_search_unconfigured', 'clip_search_quota', 'clip_search_limit', 'clip_search_unavailable', 'signed_out', 'empty'):
        start(page, reason)
        field = page.get_by_role('searchbox')
        expect(field).to_have_value('Fixture sc:42')
        field.fill('One + two')
        field.press('Enter')
        if reason == 'empty':
            expect(page.get_by_text('Других клипов не нашлось')).to_be_visible()
        assert page.evaluate('fixture.opened') == [], (reason, page.evaluate('fixture.opened'))
        explicit = page.get_by_role('button', name='Открыть поиск на YouTube')
        expect(explicit).to_be_visible()
        explicit.click()
        assert page.evaluate('fixture.opened') == ['https://www.youtube.com/results?search_query=One%20%2B%20two']
        field.fill('')
        expect(explicit).to_be_disabled()
        page.get_by_role('button',name='Прямая ссылка',exact=True).click()
        expect(field).to_have_count(0)
        link = page.get_by_role('textbox', name='Ссылка на YouTube')
        launch = page.get_by_role('button',name='Включить в плеере',exact=True)
        link.fill('https://example.com/k'); expect(launch).to_be_disabled(); link.press('Enter')
        assert len(page.evaluate('fixture.opened')) == 1
        link.fill('youtube.com/watch?v=' + VIDEO); expect(launch).to_be_enabled(); link.press('Enter')
        expect(page.locator('iframe')).to_have_attribute('title','Клип на YouTube')
        assert '/embed/' + VIDEO in page.locator('iframe').get_attribute('src')
        assert len(page.evaluate('fixture.opened')) == 1
        print("PASS:", reason, flush=True)

    for title in ('OBLADAET KENNY', 'XXXTENTACION Everybody Dies In Their Nightmares'):
        start(page)
        field = page.get_by_role('searchbox'); field.fill(title); field.press('Enter')
        expect(page.get_by_text('Результаты YouTube', exact=True)).to_be_visible()
        choice = page.get_by_role('button',name=f'{title} Fixture YouTube',exact=False)
        expect(choice.locator('img')).to_have_attribute('src', f'https://i.ytimg.com/vi/{VIDEO}/mqdefault.jpg')
        expect(choice.locator('img')).to_be_hidden()  # Abort thumbnail to exercise failed artwork layout.
        choice.click()
        expect(choice).to_have_attribute('aria-pressed','true')
        expect(page.locator('iframe')).to_have_count(0)
        assert page.evaluate('fixture.opened') == []
        expect(page.get_by_role('button',name='Открыть поиск на YouTube')).to_have_count(0)
        launch = page.get_by_role('button',name='Включить в плеере',exact=True)
        expect(launch).to_have_count(1); launch.press('Enter')
        frame = page.locator('iframe')
        expect(frame).to_have_attribute('title','Клип на YouTube')
        assert '/embed/' + VIDEO in frame.get_attribute('src')
        assert page.evaluate('fixture.opened') == []
        print("PASS:", title, flush=True)

    start(page)
    field = page.get_by_role('searchbox'); field.fill('Hold old'); field.press('Enter')
    page.wait_for_function('fixture.resolveOld !== null')
    page.evaluate('fixture.player.pos=1')
    expect(field).to_have_value('Fixture sc:44')
    page.evaluate('fixture.resolveOld()')
    expect(page.get_by_text('Hold old',exact=True)).to_have_count(0)
    expect(page.locator('iframe')).to_have_count(0)
    assert page.evaluate('fixture.opened') == []
    browser.close()
print('PASS: short list in player, empty/loading and refusal states, explicit external fallback only, real screenshot URL, keyboard, stale search')
