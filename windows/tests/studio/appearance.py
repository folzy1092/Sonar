"""WIN-A04. Устаревший профиль, реальная шторка, предпросмотр без изменения воспроизведения."""
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)


def check(page, dpr, mode):
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    run = page.evaluate
    legacy = 'full' if mode == 'dark' else 'round'
    page.goto(base + '/tests/settings-preview/fixture.html?legacy=' + legacy, wait_until='commit')
    page.wait_for_function("window.fixture?.settings.loaded", timeout=90000)
    assert run("devicePixelRatio")==dpr
    old = run("""['tabs.style','appearance.window_buttons','appearance.app_icon','appearance.font_weight',
                'mini.position','mini.progress','appearance.cover_strength','appearance.tint'].map(k=>fixture.settings.get(k))""")
    assert old == ['default','windows','puff','auto','floating',['line'],'weak','calm'], old
    look = page.locator('#look')
    look.get_by_role('button',name='Под трек',exact=True).press('Enter')
    assert run("fixture.settings.get('appearance.tint')==='calm'&&fixture.settings.get('appearance.cover_strength')==='weak'")
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function("window.listFixture && window.fixture?.settings.loaded", timeout=90000)
    run("""mode=>{
      studio.setup()
      studio.updater.auto=async()=>{}
      const {settings:s, player:p}=fixture
      s.set('appearance.mode',mode)
      s.set('tabs.style','titlebar')
      s.set('appearance.cover_theme',false)
      window.music=()=>[p.current.ref,p.playing,p.positionMs,fixture.music.slice()]
      window.state=()=>['appearance.mode','tabs.style','mini.style','appearance.font_size','appearance.studio_layout'].map(k=>s.get(k))
    }""", mode)
    music=run("music()")
    for key, scale in [('=',110),('=',125),('-',110),('0',100)]:
        page.keyboard.press('Control+'+key)
        page.wait_for_function('v=>fixture.settings.get("appearance.scale_window")===v',arg=scale)
    settings=page.get_by_role('button',name='Настройки',exact=True).first
    settings.press('Enter')
    panel=page.locator('.panel[aria-label="Настройки"]')
    panel.get_by_role('button',name='Вид',exact=True).first.press('Enter')
    layout=panel.get_by_role('switch',name='Крупный шрифт и плотная сетка')
    layout.press('Space')
    expect(layout).to_have_attribute('aria-checked','true')
    before=run('state()')
    panel.get_by_role('button',name='Стиль',exact=True).press('Enter')
    for title,surface in [('Sonar','monolith'),('Классика','classic')]:
        button = panel.locator('button.pick').filter(has=page.locator('.name',has_text=title)).first
        button.press('Enter')
        expect(button).to_have_attribute('aria-pressed','true')
        page.wait_for_function('v=>document.documentElement.dataset.surface===v',arg=surface)
        assert run('state()')==before
        assert run("document.documentElement.classList.contains('light')")== (mode=='light')
        assert run("document.documentElement.hasAttribute('data-studio-layout') && document.documentElement.scrollWidth<=innerWidth")
        page.screenshot(path=out/f'{mode}-{surface}.png')
    preview=panel.locator('.live-demo')
    preview.get_by_role('button',name='Сигнал',exact=True).first.press('Enter')
    assert run("music()")==music
    page.keyboard.press('Escape')
    expect(settings).to_be_focused()
    assert not run('listFixture.settingsPanel.open')
    settings.press('Enter')
    page.get_by_role('button',name='Закрыть настройки',exact=True).first.click(position={'x':25,'y':23})
    expect(settings).to_be_focused()
    assert not errors, errors
    print(mode,dpr,'PASS legacy, scale shortcuts, layout, style, preview, focus')


with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    for mode,dpr in [('dark',1.25),('light',1.5)]:
        page=browser.new_page(viewport={'width':1280,'height':720},device_scale_factor=dpr,reduced_motion='reduce')
        page.set_default_timeout(12000)
        try:
            check(page,dpr,mode)
        except Exception:
            page.screenshot(path=out/f'{mode}-failure.png')
            print(page.evaluate('[document.activeElement?.tagName,document.activeElement?.className,document.documentElement.dataset.surface]'))
            raise
        finally:
            page.close()
    browser.close()
