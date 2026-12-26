"""Экран комнаты и меню плеера в Helium, без внешних сервисов и реального звука."""
import os
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5271').rstrip('/') + '/tests/rooms/preview.html'
shots = os.getenv('SONAR_SCREENSHOTS')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),
                                 args=['--disable-gpu', '--no-proxy-server'])
    errors = []
    for w, h, lang, scale, style in [
        (1280,720,'ru',1,'classic'), (375,820,'de',1.25,'classic'),
        (1340,1240,'uk',1.25,'edge'), (1240,900,'pl',1,'classic'),
        (1920,1080,'es',1,'edge'), (720,640,'en',1,'edge'),
    ]:
        page = browser.new_page(viewport={'width':w,'height':h},locale=lang,reduced_motion='reduce')
        page.on('pageerror',lambda e:errors.append(str(e)))
        page.route('https://**',lambda route: route.abort())
        page.goto(f'{url}?lang={lang}&style={style}&controls',wait_until='domcontentloaded')
        page.wait_for_function("!!window.fixture",timeout=12000)
        page.evaluate('(n) => document.documentElement.style.setProperty("--fs", n)', str(scale))
        now = page.locator('.now')
        expect(now).to_be_visible()
        rate = '1.25×' if lang == 'en' else '1,25×'
        expect(now.locator('.room-speed b')).to_contain_text(rate)
        expect(page.locator('button.speed')).to_have_text(rate)
        expect(now.get_by_role('slider')).to_have_count(0)
        page.locator('button.speed').click()
        menu = page.locator('[data-local-menu=speed]')
        expect(menu.locator('.room-speed b')).to_contain_text(rate)
        expect(menu.locator('.presets:not(.space)')).to_have_count(0)
        page.keyboard.press('Escape')
        toggle = now.locator('.big')
        toggle.press('Enter')
        assert page.evaluate("fixture.roomLive.localPaused")
        page.evaluate('snapshot({pos:1}); snapshot({pos:2,playing:false}); snapshot({playing:true})')
        assert page.evaluate("fixture.roomLive.localPaused && fixture.commands.length === 0")
        now.locator('button.sync').press('Enter')
        assert not page.evaluate("fixture.roomLive.localPaused")
        page.evaluate("snapshot({playing:false})")
        expect(toggle).to_be_disabled()
        page.evaluate("snapshot({djs:['me']})")
        slider = now.get_by_role('slider')
        expect(slider).to_be_visible()
        slider.scroll_into_view_if_needed()
        box = slider.bounding_box()
        x, y = box['x'] + box['width']/2, box['y'] + box['height']/2
        page.mouse.move(x,y)
        page.mouse.down()
        page.mouse.move(x-60,y,steps=5)
        expect(slider).to_have_attribute('aria-valuenow','1.35')
        assert page.evaluate('!fixture.commands.length')
        page.mouse.up()
        assert page.evaluate('fixture.commands.map(c=>c.op)') == [{'type':'speed.set','speed':1.35}]
        assert not page.evaluate('fixture.roomLive.room.playing')
        page.evaluate("snapshot({speed:1.35})")
        page.mouse.move(x,y)
        page.mouse.down()
        page.mouse.move(x+60,y)
        page.evaluate("snapshot({djs:[]})")
        page.mouse.up()
        expect(slider).to_have_count(0)
        assert page.evaluate('fixture.commands.length === 1')
        page.evaluate("snapshot({host:'me',leader:'other',playing:true})")
        expect(toggle).to_be_enabled()
        expect(now.get_by_role('slider')).to_be_visible()
        expect(page.locator('.members [aria-pressed]')).to_have_count(1)
        toggle.press('Space')
        assert page.evaluate('fixture.commands.at(-1).op.type') == 'pause'
        page.evaluate("snapshot({playing:false})")
        slider.press('ArrowRight')
        assert page.evaluate('fixture.commands.at(-1).op') == {'type':'speed.set','speed':1.36}
        if shots:
            page.screenshot(path=Path(shots) / f'controls-{lang}.png')
        assert page.evaluate('document.querySelector("#screen").scrollWidth <= innerWidth+1'), lang
        assert not errors, errors
        print('ok', lang, w, style, flush=True)
        page.close()
    browser.close()
