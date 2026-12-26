"""Проверка компонента редактора с реальным рендером синтетических импульсов."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width":360,"height":800},reduced_motion="reduce")
    page.set_default_timeout(45000)
    errors = []
    page.on('pageerror',lambda e: (errors.append(str(e)), print('pageerror',e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    page.goto(base+'/tests/studio/adjust.html', wait_until='domcontentloaded')
    page.wait_for_function("!!window.audit || !!document.querySelector('vite-error-overlay')")
    page.get_by_role('button',name='Настроить пробу').click()
    assert page.locator('svg rect').count()==4
    start = page.get_by_role('slider',name='Начало перехода')
    swap = page.get_by_role('slider',name='Передача баса')
    end = page.get_by_role('slider',name='Конец перехода')
    start.press('ArrowRight')
    end.press('ArrowLeft')
    assert page.evaluate("audit.next.plan.outMs === 84500 && audit.next.plan.endAMs === 99500")
    swap.press('ArrowRight')
    assert page.evaluate("audit.next.plan.bassSwapBar === 4")
    page.get_by_role('switch',name='Привязка к долям').press('Space')
    swap.press('ArrowRight')
    assert page.evaluate("audit.next.plan.bassSwapBar > 4 && audit.next.plan.bassSwapBar < 4.005")
    page.screenshot(path=out/'edit.png', animations='disabled')
    seconds,channels,finite=page.evaluate('audit.render()')
    assert abs(seconds-42)<0.001 and channels==2 and finite
    page.get_by_role('button',name='Сохранить пробу').click()
    page.get_by_text('Проба сохранена на этом устройстве.').wait_for()
    page.get_by_role('button',name='Отмена').click()
    assert page.evaluate('audit.next.plan.bassSwapBar === 4')
    page.get_by_role('button',name='Как было').click()
    assert page.evaluate('audit.next === null && !audit.invalid && audit.original.plan.outMs === 84000')
    page.reload(wait_until='domcontentloaded')
    page.get_by_role('button',name='Настроить пробу').click()
    page.get_by_role('button',name='Открыть пробу').click()
    page.wait_for_function('audit.next?.plan.bassSwapBar > 4 && audit.next.plan.outMs === 84500')
    page.get_by_role('button',name='Как было').click()
    page.evaluate('audit.replaced = true')
    page.get_by_role('button',name='Открыть пробу').click()
    page.get_by_text('Запись или переход изменились.').wait_for()
    assert page.evaluate('!audit.next')
    for lang in ('de','pl','uk','es','en'):
        page.evaluate("l => audit.settings.set('general.language',l)",lang)
        assert page.evaluate("document.body.scrollWidth <= innerWidth && [...document.querySelectorAll('button')].every(b=>b.scrollWidth<=b.clientWidth+1)")
    assert not errors,errors
    print('OK 360px, 6 языков, клавиатура, два шага настройки, отмена и сброс. Рендер',seconds,channels,finite)
    browser.close()
