"""Actual fullscreen player and Sonar styles; all media/search/lyrics are synthetic fixtures."""
import os
from playwright.sync_api import sync_playwright, expect

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187/tests/clip-entry/layout.html')
VIDEO = 'sFG_1BkjmTw'
SIZES = [(1296, 821), (1224, 773), (1058, 609), (860, 450)]

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-webgl'])
    for width, height in SIZES:
        p = browser.new_page(locale='ru-RU', viewport={'width': width, 'height': height}, reduced_motion='reduce')
        p.set_default_timeout(10000)
        failures = []
        p.on('pageerror', lambda e: failures.append(str(e)))
        p.route('https://**', lambda route: route.abort())
        p.route('https://www.youtube-nocookie.com/embed/**', lambda route: route.fulfill(content_type='text/html', body='Local iframe'))
        p.goto(URL)
        p.wait_for_function('!!window.fixture')
        p.evaluate("""async () => {
          const {api} = await import('/src/lib/api.ts')
          const {lyrics} = await import('/src/lyrics/lyrics.svelte.ts')
          const items = Array.from({length: 12}, (_, i) => ({text: 'Строка '+i, time: i*10, duration: 10}))
          items[2].text += ' · ' + 'Длинная фраза '.repeat(24)
          fixture.lyrics = lyrics
          fixture.items = items
          fixture.setLyrics = isSynced => {
            lyrics.ref = 'sc:42'
            lyrics.data = {source:'server',lines:items,isSynced}
            lyrics.status = 'ready'
            fixture.player.positionMs = 22_000
          }
          api.clipSearch = async () => { throw Error('clip_search_unavailable') }
        }""")
        p.get_by_title('Клипы', exact=True).click()
        expect(p.get_by_text('YouTube сейчас не отвечает', exact=True)).to_be_visible()
        panel = p.locator('.entry-panel')
        search = p.get_by_role('searchbox')
        btn = p.get_by_role('button', name='Прямая ссылка', exact=True)
        expect(search).to_be_visible()
        first = panel.bounding_box()
        frame = p.locator('.frame').bounding_box()
        assert abs((first['x'] + first['width']/2) - (frame['x'] + frame['width']/2)) < 2, (width, first, frame)
        input_css = "el => { const s=getComputedStyle(el); return [s.borderRadius,s.minHeight,s.backgroundColor] }"
        search_style = search.evaluate(input_css)
        search.fill('One + two')
        p.get_by_role('button', name='Открыть поиск на YouTube').click()
        p.wait_for_function("fixture.opened.length === 1")
        assert p.evaluate('fixture.opened[0]') == 'https://www.youtube.com/results?search_query=One%20%2B%20two'
        btn.click()
        link = p.get_by_role('textbox', name='Ссылка на YouTube')
        expect(link).to_be_visible()
        second = panel.bounding_box()
        assert abs(first['x'] - second['x']) < 2 and abs(first['width'] - second['width']) < 2
        link_style = link.evaluate(input_css)
        assert search_style == link_style and float(search_style[1][:-2]) >= 36, (search_style, link_style)
        link.fill('youtube.com/watch?v=' + VIDEO)
        link.press('Enter')
        expect(p.locator('iframe')).to_have_count(1)
        p.evaluate('fixture.setLyrics(true)')

        if height >= 609:
            lyrics = p.locator('.clip-lines .lines')
            expect(lyrics.locator('p')).to_have_count(3)
            expect(lyrics.locator('.cur')).to_contain_text('Строка 2')
            clipped = lyrics.evaluate("""el => {
              const bounds=el.getBoundingClientRect();
              return [...el.querySelectorAll('p')].some(p=>{const r=p.getBoundingClientRect();return r.top<bounds.top-.2||r.bottom>bounds.bottom+.2})
            }""")
            assert not clipped
            assert lyrics.locator('.cur').evaluate("e => getComputedStyle(e).textOverflow") == 'ellipsis'
            lyrics.focus()
            lyrics.press('ArrowDown')
            expect(lyrics.locator('.cur')).to_have_text('Строка 3')
            lyrics.hover()
            p.mouse.wheel(0, 60)
            expect(lyrics.locator('.cur')).to_have_text('Строка 4')
            p.get_by_role('button',name='Продолжить').click()
            expect(lyrics.locator('.cur')).to_contain_text('Строка 2')

            p.evaluate('fixture.setLyrics(false)')
            expect(lyrics.locator('p')).to_have_count(3)
            expect(lyrics.locator('.cur')).to_have_count(0)
            lyrics.focus()
            lyrics.press('ArrowDown')
            expect(lyrics.locator('p').first).to_have_text('Строка 1')
            lyrics.hover()
            p.mouse.wheel(0, 60)
            expect(lyrics.locator('p').first).to_contain_text('Строка 2')

            p.get_by_role('button',name='Вид и текст',exact=True).click()
            p.get_by_role('button',name='Только текст',exact=True).click()
            p.keyboard.press('Escape')
            full = p.locator('.clip-text .full')
            expect(full).to_be_visible()
            assert full.evaluate("el => getComputedStyle(el).scrollbarWidth") == 'none'
            full.focus()
            full.press('PageDown')
            p.wait_for_function("document.querySelector('.clip-text .full').scrollTop > 0")
        assert p.locator('.fs').evaluate("el => el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.clientHeight + 1")
        assert not failures, failures
        print(f'PASS {width}×{height}: unified centered fields, no viewport overflow, iframe and lyric behavior', flush=True)
        p.close()
    browser.close()
