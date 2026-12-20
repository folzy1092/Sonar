"""Search through FullPlayer with a recorded native opener and synthetic provider replies."""
import os
from playwright.sync_api import sync_playwright, expect

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox','--disable-dev-shm-usage'])
    for reason in ['clip_search_unconfigured', 'clip_search_quota', 'clip_search_limit', 'clip_search_unavailable', 'signed_out', 'empty']:
        page = browser.new_page(locale='ru-RU')
        page.route('https://**', lambda route: route.abort())
        page.goto(os.getenv('SONAR_FIXTURE','http://127.0.0.1:5187/tests/clip-entry/smoke.html'))
        page.wait_for_function('!!window.fixture')
        page.evaluate("""async reason => {
          const {api} = await import('/src/lib/api.ts')
          api.clipSearch = async () => { if (reason==='empty') return {items:[]}; throw Error(reason) }
        }""",reason)
        page.get_by_title('Клипы', exact=True).click()
        field = page.get_by_role('searchbox')
        expect(field).to_have_value('Fixture sc:42')
        field.fill('One + two')
        if reason == 'empty':
            field.press('Enter')
            expect(page.get_by_text('Других клипов не нашлось')).to_be_visible()
            page.get_by_role('button',name='Открыть поиск на YouTube').click()
        else:
            field.press('Enter')
        page.wait_for_function('fixture.opened.length > 0')
        assert page.evaluate('fixture.opened') == ['https://www.youtube.com/results?search_query=One%20%2B%20two'], (reason, field.input_value(), page.evaluate('fixture.opened'))
        field.fill('')
        expect(page.get_by_role('button',name='Открыть поиск на YouTube')).to_be_disabled()
        page.get_by_role('button',name='Вставить ссылку').click()
        url=page.get_by_role('textbox',name='YouTube URL'); url.fill('https://example.com/k')
        expect(page.get_by_role('button',name='Смотреть в Sonar')).to_be_disabled()
        url.fill('https://youtu.be/abcdefghijk')
        expect(page.get_by_role('button',name='Смотреть в Sonar')).to_be_enabled()
        page.close()
    browser.close()
    print('PASS: missing/refused key, quota, 429, upstream, signed out and empty; edited query, Return, manual link')
