"""Проверяет реальную SocialPage через Vite. Состояние сети и плеера синтетическое."""
import os
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

base = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5271').rstrip('/') + '/tests/rooms/preview.html'
shots = os.getenv('SONAR_SCREENSHOTS')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),
                                 args=['--disable-gpu', '--no-proxy-server'])
    errors = []
    for w, h, lang, style, scale in [
        (1280, 720, 'ru', 'classic', 1), (1340, 1240, 'uk', 'edge', 1.25),
        (1240, 800, 'pl', 'classic', 1.25), (1920, 1080, 'es', 'edge', 1),
        (375, 820, 'de', 'classic', 1.25), (720, 670, 'en', 'edge', 1),
    ]:
        page = browser.new_page(viewport={'width': w, 'height': h}, locale=lang,
                                reduced_motion='reduce', device_scale_factor=scale)
        page.on('pageerror', lambda e: errors.append(str(e)))
        page.route('https://**', lambda route: route.abort())
        page.goto(f'{base}?lang={lang}&style={style}', wait_until='domcontentloaded')
        opener = page.locator('.create')
        opener.press('Enter')
        panel = page.locator('.room-start')
        expect(panel).to_contain_text('37 / 255 · 0:31')
        page.evaluate('(n) => document.documentElement.style.setProperty("--fs", n)', str(scale))
        choices = panel.locator('.seg button')
        expect(choices.first).to_be_focused()
        expect(choices.first).to_have_attribute('aria-pressed', 'true')
        panel.locator('summary').press('Enter')
        expect(panel.locator('li[aria-current]')).to_contain_text('38')
        expect(panel.locator('.steps')).to_contain_text('8 / 51')
        panel.locator('.steps button').last.click()
        expect(panel.locator('.steps')).to_contain_text('9 / 51')
        panel.locator('.steps button').first.click()
        expect(panel.locator('li[aria-current]')).to_contain_text('38')
        assert page.evaluate('document.querySelector("#screen").scrollWidth <= innerWidth'), (w,lang)
        assert panel.evaluate('el => el.scrollWidth <= el.clientWidth + 1'), (w, lang)
        panel.evaluate("el => el.scrollIntoView({block: 'start', behavior: 'instant'})")
        expect(choices.first).to_be_in_viewport()
        large = panel.bounding_box()['height'] > h
        if shots:
            if large:
                page.screenshot(path=Path(shots) / f'room-{w}-{lang}-top.png')
            else:
                panel.screenshot(path=Path(shots) / f'room-{w}-{lang}.png')
        panel.locator('.actions .primary').focus()
        expect(panel.locator('.actions .primary')).to_be_in_viewport()
        if shots and large:
            page.screenshot(path=Path(shots) / f'room-{w}-{lang}-actions.png')
        choices.nth(1).press('Space')
        expect(panel).to_contain_text('1 / 1 · 0:31')
        choices.last.click()
        expect(panel.locator('summary')).to_have_count(0)
        page.keyboard.press('Escape')
        expect(opener).to_be_focused()
        if lang == 'ru':
            opener.click()
            action = panel.locator('.actions .primary')
            page.evaluate('fixture.player.entryIds[0] += 1')
            action.click()
            expect(panel).to_contain_text('Очередь изменилась')
            assert not page.evaluate('fixture.posts.length')
            action.click()
            page.evaluate('fixture.player.positionMs = 42000')
            action.click()
            posts = page.evaluate('fixture.posts')
            assert len(posts) == 8 and posts[:4] == posts[4:], posts
            assert posts[3][1]['position_ms'] == 31000 and posts[3][1]['pos'] == 36
            refs = [ref for _, group in posts[:3] for ref in group['refs']]
            assert refs == ['sc:' + str(i % 36) for i in range(256) if i != 1]
            page.keyboard.press('Escape')
            page.evaluate('fixture.setRows(1002)')
            opener.click()
            expect(action).to_be_disabled()
            choices.nth(1).click()
            expect(action).to_be_enabled()
            page.keyboard.press('Escape')
            page.evaluate('fixture.setRows(0)')
            opener.click()
            expect(choices).to_have_count(0)
            expect(panel).to_contain_text('Пустая комната')
            page.evaluate('fixture.offline.on = true')
            expect(panel).to_have_count(0)
            expect(page.locator('.social')).to_contain_text('Офлайн')
            page.evaluate('fixture.offline.on = false; fixture.roomLive.loaded = false; fixture.roomLive.loadFailed = true')
            expect(page.locator('.loading')).not_to_be_empty()
            expect(opener).to_have_count(0)
        page.close()
        print(f'{lang} {w}×{h} {style} ×{scale} OK')
    browser.close()
    assert errors == [], errors
