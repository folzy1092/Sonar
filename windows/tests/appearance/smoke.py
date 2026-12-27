"""UX-01/02. Настройки App.svelte в чистой вкладке Helium. Vite только на loopback."""
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect
from matrix import matrix

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5287').rstrip('/')
if urlsplit(base).hostname != '127.0.0.1':
    raise ValueError('Нужен локальный стенд')
url = base + '/tests/appearance/index.html'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)


def boot(page, suffix=''):
    page.goto(url + suffix, wait_until='commit')
    page.wait_for_function('window.audit?.settings.loaded', timeout=90000)
    page.wait_for_function("document.documentElement.dataset.surface")
    page.evaluate("()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>r())))")


def show(page, tab, name):
    page.evaluate('([t,s])=>audit.settingsPanel.show(t,s)', [tab,name])
    page.locator('.panel.open h1,.panel.open h2').first.wait_for()


def profile(page):
    run = page.evaluate
    run("""sessionStorage.setItem('appearance', JSON.stringify({
      'appearance.icon_stroke':1.5, 'appearance.style':'echo', 'appearance.classic_switched':true,
      'appearance.scale_window':125, 'tabs.style':'compact', 'tabs.position':'right', 'mini.style':'full',
      'mini.position':'bottom_inset', 'mini.progress':'background'
    }))""")
    boot(page, '?error')
    writes = run("audit.writes.filter(k=>/^(appearance|tabs|mini)\\./.test(k))")
    print('failure writes', writes)
    boot(page)
    print('reloaded', read(page))
    assert not writes
    assert run("audit.settings.get('mini.position')") == 'floating'
    assert run("audit.settings.get('mini.progress')") == ['background']
    assert read(page) == [125, 'compact', 'right', 1.5, 'full']


def read(page):
    return page.evaluate("""['appearance.scale_window','tabs.style','tabs.position','appearance.icon_stroke','mini.style'].map(k=>audit.settings.get(k))""")


def select(page):
    show(page, 'interface', 'style')
    trigger = page.locator('.panel.open button[aria-haspopup=listbox]').first
    trigger.scroll_into_view_if_needed()
    trigger.press('Enter')
    page.locator('.panel.open [role=listbox]').first.wait_for()
    expect(page.get_by_role('listbox',name='Шрифт интерфейса')).to_be_visible()
    expect(page.locator('.opt[aria-selected=true]')).to_be_focused()
    old = page.evaluate("audit.settings.get('appearance.font')")
    page.keyboard.press('ArrowDown')
    expect(page.locator('.opt:focus')).to_have_attribute('aria-selected','false')
    page.keyboard.press('End')
    last = page.locator('.opt').last
    expect(last).to_be_focused()
    expect(last).to_be_in_viewport()
    page.wait_for_timeout(300)
    page.screenshot(path=out/'font.png')
    assert 'Шрифт интерфейса' in trigger.aria_snapshot()
    page.keyboard.press('Escape')
    assert page.evaluate("audit.settings.get('appearance.font')") == old
    expect(trigger).to_be_focused()
    trigger.press('ArrowDown')
    page.keyboard.press('Home')
    first = page.locator('.opt').first
    expect(first).to_be_focused()
    name = first.inner_text()
    page.keyboard.press('Enter')
    expect(trigger).to_contain_text(name)
    trigger.press('Space')
    expect(page.locator('.opt[aria-selected=true]')).to_be_focused()
    page.keyboard.press('Tab')
    expect(page.locator('.panel.open [role=listbox]')).to_have_count(0)
    expect(page.locator('.panel.open button[aria-haspopup=listbox]').nth(1)).to_be_focused()
    trigger.click()
    page.locator('.panel.open h1.title').click()
    expect(page.locator('.panel.open [role=listbox]')).to_have_count(0)
    trigger.focus()
    expect(trigger).to_be_focused()


def mini(page):
    show(page, 'player', 'mini')
    radio = page.get_by_role('radiogroup',name='Стиль',exact=True).locator('[aria-checked=true]')
    radio.press('ArrowRight')
    print('mini selection', read(page))
    assert read(page)[-1] == 'rounded'


def monitor(page):
    show(page,'player','overlay')
    mode = page.get_by_role('radiogroup',name='Режим',exact=True)
    disabled = mode.get_by_role('radio',name='Отключен',exact=True)
    disabled.press('Space')
    disabled.press('Tab')
    assert not page.evaluate("!!document.activeElement.closest('.dimmable')")
    expect(page.locator('.dimmable.off[inert]')).to_have_count(2)
    hidden = page.locator('.scheme .plaque')
    assert not hidden.evaluate("e=>{e.focus();return e===document.activeElement}")
    # Playwright находит и DOM в inert. Сверяем дерево, которое сам Chromium отдаёт диктору.
    ax = page.context.new_cdp_session(page)
    def slider():
        tree = ax.send('Accessibility.getFullAXTree')['nodes']
        return [n for n in tree if not n['ignored'] and n['role']['value'] == 'slider'
                and n.get('name', {}).get('value') == 'Положение на экране']
    assert not slider()
    disabled.press('End')
    expect(mode.get_by_role('radio',name='Карточка')).to_be_checked()
    expect(page.locator('.dimmable[inert]')).to_have_count(0)
    expect(page.get_by_role('slider',name='Положение на экране')).to_be_visible()
    assert len(slider()) == 1
    knob = page.locator('.panel.open .scheme .plaque')
    knob.scroll_into_view_if_needed()
    knob.press('End')
    expect(page.locator('.scheme button.dot[aria-pressed=true]')).to_have_accessible_name('Снизу справа')
    page.screenshot(path=out/'monitor.png')
    expect(knob).to_have_attribute('aria-valuenow','8')
    knob.press('Home')
    expect(knob).to_have_attribute('aria-valuenow','0')
    knob.press('ArrowDown')
    knob.press('ArrowRight')
    expect(knob).to_have_attribute('aria-valuetext','Посередине по центру')
    expect(knob).to_be_focused()
    assert knob.evaluate("e=>getComputedStyle(e).outlineWidth==='2px'")
    page.screenshot(path=out/'middle.png')
    assert knob.evaluate("""e=>{
        const box=e.getBoundingClientRect()
        return [...e.closest('.scheme').querySelectorAll('.label>*')].every(n=>{
            const r=n.getBoundingClientRect()
            return r.top>=box.bottom || r.bottom<=box.top
        })
    }""")
    page.locator('.scheme button.dot').last.click()
    expect(knob).to_have_attribute('aria-valuenow','8')
    assert all(x >= 23.9 for x in page.locator('.scheme button.dot').evaluate_all(
        "els=>els.flatMap(e=>{let b=e.getBoundingClientRect();return [b.width,b.height]})"))
    tree = page.locator('.scheme').aria_snapshot()
    assert 'Снизу справа' in tree and 'Положение на экране' in tree
    (out/'monitor.txt').write_text(tree,encoding='utf8')
    node, = slider()
    # Helium передаёт value числом. Для чтения положения у ползунка есть текстовое описание.
    expect(knob).to_have_attribute('aria-valuetext','Снизу справа')
    print('AX',node['name']['value'],node.get('value'),node.get('description'))
    assert node['value']['value'] == 8 and node['description']['value'] == 'Снизу справа'
    ax.detach()


def independent(page):
    show(page,'interface','look')
    scale = page.get_by_role('group',name='Масштаб',exact=True)
    scale.get_by_role('button',name='110%',exact=True).press('Space')
    assert read(page) == [110,'compact','right',1.5,'rounded'], read(page)
    tabs = page.get_by_role('radiogroup', name='Стиль вкладок')
    tabs.locator('[aria-checked=true]').press('ArrowLeft')
    assert read(page) == [110,'default','right',1.5,'rounded'], read(page)
    place = page.get_by_role('radiogroup',name='Позиция вкладок')
    place.locator('[aria-checked=true]').press('ArrowLeft')
    assert read(page) == [110,'default','left',1.5,'rounded'], read(page)
    show(page,'interface','style')
    width = page.get_by_role('group',name='Толщина линий')
    width.get_by_role('button',name='2',exact=True).press('Enter')
    assert read(page) == [110,'default','left',2,'rounded'], read(page)
    page.screenshot(path=out/'stroke.png')
    show(page,'player','mini')
    page.get_by_role('radio', name='Дек', exact=True).click()
    assert read(page) == [110,'default','left',2,'deck'], read(page)
    assert page.locator('.panel.open [role=radiogroup]').first.locator('[tabindex="0"]').count() == 1
    boot(page)
    assert read(page) == [110,'default','left',2,'deck'], read(page)
    show(page,'interface','style')
    expect(width.get_by_role('button',name='2',exact=True)).to_have_attribute('aria-pressed','true')
    expect(page.locator('svg.classic-icon').first).to_have_attribute('stroke-width','2')
    assert page.evaluate("audit.settings.get('overlay.position')") == 'br'
    print('restart',read(page))


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    errors = []
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.set_default_timeout(6000)
    boot(page)
    failed = []
    for check in ((monitor,) if '--overlay' in sys.argv else (profile,select,mini,monitor,independent)):
        try:
            check(page)
            print('PASS',check.__name__)
        except Exception as exc:
            print('FAIL',check.__name__, str(exc)[:450])
            page.screenshot(path=out/(check.__name__+'-failed.png'))
            failed.append(check.__name__)
    try:
        if '--overlay' not in sys.argv:
            matrix(page,out)
    except Exception:
        page.screenshot(path=out/'matrix-failed.png')
        raise
    finally:
        browser.close()
    assert not errors and not failed,(errors,failed)
