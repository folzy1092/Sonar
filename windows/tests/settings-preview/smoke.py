"""Actual Svelte settings components; native IPC stub only, no account or audio."""
import os, re
from itertools import product
from playwright.sync_api import sync_playwright, expect
url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187') + '/tests/settings-preview/fixture.html'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM','/usr/bin/chromium'), args=['--disable-dev-shm-usage','--disable-gpu'])
    sizes = [(1280,720,'dark'),(1340,1240,'light'),(1240,900,'dark'),(1920,1080,'light')]
    for platform, (width,height,mode) in product(('Win32', 'MacIntel'), sizes):
        page=browser.new_page(viewport={'width':width,'height':height},locale='ru-RU')
        # Платформа определяется при загрузке модуля, до создания компонентов.
        page.add_init_script(f"Object.defineProperty(navigator, 'platform', {{value: '{platform}'}})")
        page.route('https://**',lambda route:route.abort())
        errors=[]
        page.on('pageerror',lambda e: errors.append(str(e)))
        page.goto(url,wait_until='domcontentloaded',timeout=90000)
        look=page.locator('#look')
        style=page.locator('#style')
        expect(look.get_by_role('button',name='Под трек',exact=True)).to_be_visible(timeout=60000)
        page.evaluate("fixture.settings.set('appearance.mode', '"+mode+"')")
        expect(look.get_by_text('Сила темы под обложку',exact=True)).to_have_count(0)
        look.get_by_role('button',name='Под трек',exact=True).click()
        assert page.evaluate("fixture.settings.get('appearance.cover_strength')")=='strong'
        assert page.evaluate("fixture.settings.get('appearance.tint')")=='full'
        assert page.evaluate("fixture.settings.get('appearance.app_icon')")=='puff'
        look.get_by_role('button',name='Настроить выбранную тему').click()
        expect(look.get_by_text('Сила темы под обложку',exact=True)).to_be_visible()
        look.get_by_role('button',name='Слабо',exact=True).click()
        assert page.evaluate("fixture.settings.get('appearance.cover_strength')")=='weak'
        look.get_by_role('button',name='Спокойно',exact=True).click()
        look.get_by_role('button',name='Под трек',exact=True).click(button='right')
        expect(look.get_by_text('Сила темы под обложку',exact=True)).to_have_count(0)
        # Сменили тему и вернулись. Выбранные сила и подкраска не сбрасываются.
        look.locator('.theme').nth(1).click()
        look.get_by_role('button',name='Под трек',exact=True).click()
        assert page.evaluate("fixture.settings.get('appearance.cover_strength')")=='weak'
        assert page.evaluate("fixture.settings.get('appearance.tint')")=='calm'
        icon = look.get_by_text('Значок приложения',exact=True)
        if platform == 'MacIntel':
            expect(icon).to_be_visible()
            expect(look.get_by_text('В Dock и строке меню, пока Sonar открыт',exact=True)).to_be_visible()
        else:
            expect(icon).to_have_count(0)
        expect(look.get_by_text('Жирность шрифта',exact=True)).to_have_count(0)
        demo=style.locator('.live-demo')
        expect(demo.locator('.demo-player')).to_have_count(1)
        demo.get_by_role('button',name='Сигнал',exact=True).first.click()
        expect(demo.locator('.preview-art')).to_have_class(re.compile(r"\bfx-run\b"),timeout=1000)
        demo.get_by_role('button',name='Тактиль',exact=True).nth(1).click()
        expect(demo.locator('.demo-heart')).to_have_class(re.compile(r"\bliked\b"),timeout=1000)
        demo.get_by_role('button',name='Круг',exact=True).click()
        expect(demo.locator('.ld.ring')).to_be_visible(timeout=1000)
        assert not page.evaluate('fixture.player.playing')
        assert not errors,errors
        if os.getenv('SONAR_PREVIEW_DIR'):
            page.screenshot(path=os.path.join(os.environ['SONAR_PREVIEW_DIR'],f'sonar-{platform}-a3-{width}-{mode}.png'))
        page.close()
        print(platform,width,mode,'pass',flush=True)
    browser.close()
