"""Проверка компонента редактора с реальным рендером синтетических импульсов."""
import json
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
    # Вызов браузерного API перехватывается до доступа к системному буферу.
    page.add_init_script('''window.localClip = null
    Object.defineProperty(navigator,'clipboard',{value:{async writeText(text) {
        if (window.blockCopy) throw new Error('denied')
        window.localClip = text
    }}})''')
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
    page.get_by_role('button',name='Рецепт перехода').click()
    page.get_by_role('button',name='Копировать рецепт').click()
    page.get_by_text('Скопировано', exact=True).wait_for()
    recipe = page.evaluate('localClip')
    assert json.loads(recipe)['start'] == 1 and not any(x in recipe for x in ['studio','local:', 'https', 'owner'])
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
    page.get_by_role('button',name='Рецепт перехода').click()
    field = page.get_by_role('textbox',name='Вставь рецепт')
    field.fill(recipe)
    field.press('Enter')
    page.get_by_text('Запись или переход изменились.').wait_for()
    assert page.evaluate('!audit.next')
    page.evaluate('audit.replaced = false')
    field.fill(recipe.replace('"version":1','"version":2'))
    field.press('Enter')
    page.get_by_text('Проверь версию рецепта и границы перехода.').wait_for()
    assert page.evaluate('!audit.next')
    before = page.evaluate('JSON.stringify(localStorage)')
    field.fill(recipe)
    field.press('Enter')
    page.get_by_text('Рецепт применён к пробе B.').wait_for()
    assert page.evaluate('audit.next.plan.bassSwapBar === 4 + 1/256 && audit.next.plan.outMs === 84500')
    assert page.evaluate('JSON.stringify(localStorage)') == before
    assert page.evaluate('audit.render()') == [seconds,channels,finite]
    # Импорт целых меток включает привязку. Отмена возвращает прежний шаг и точную позицию.
    snap = page.get_by_role('switch', name='Привязка к долям')
    undo = page.get_by_role('button', name='Отмена')
    whole = json.dumps({**json.loads(recipe), 'swap': 17}, separators=(',', ':'))
    field.fill(whole)
    field.press('Enter')
    page.get_by_text('Рецепт применён к пробе B.').wait_for()
    assert snap.get_attribute('aria-checked') == 'true'
    assert float(swap.get_attribute('aria-valuenow')) == 17
    undo.click()
    assert float(swap.get_attribute('aria-valuenow')) == 17 + 1/64
    assert snap.get_attribute('aria-checked') == 'false'
    swap.press('ArrowRight')
    assert float(swap.get_attribute('aria-valuenow')) == 17 + 2/64
    undo.click()
    snap.press('Space')
    assert float(swap.get_attribute('aria-valuenow')) == 17
    undo.click()
    assert float(swap.get_attribute('aria-valuenow')) == 17 + 1/64
    assert snap.get_attribute('aria-checked') == 'false'
    page.evaluate('window.blockCopy = true')
    page.get_by_role('button',name='Копировать рецепт').click()
    page.get_by_text('Скопируй выделенный рецепт вручную.').wait_for()
    assert field.evaluate('el=>document.activeElement===el && el.selectionStart===0 && el.selectionEnd===el.value.length')
    page.screenshot(path=out/'recipe.png',animations='disabled',full_page=True)
    assert json.loads(field.input_value())['swap'] == 17 + 1/64
    # После правки нельзя скопировать старый результат. Введённый вручную текст не стирается.
    swap.press('ArrowRight')
    assert field.input_value() == ''
    assert page.get_by_role('button',name='Применить к пробе B').is_disabled()
    field.fill(whole)
    swap.press('ArrowLeft')
    assert field.input_value() == whole
    page.get_by_role('button',name='Копировать рецепт').click()
    page.get_by_text('Скопируй выделенный рецепт вручную.').wait_for()
    assert field.input_value() != whole
    swap.press('ArrowRight')
    assert field.input_value() == whole
    assert page.evaluate('JSON.stringify(localStorage)') == before
    for lang in ('de','pl','uk','es','en'):
        page.evaluate("l => audit.settings.set('general.language',l)",lang)
        assert page.evaluate("document.body.scrollWidth <= innerWidth && [...document.querySelectorAll('button')].every(b=>b.scrollWidth<=b.clientWidth+1)")
    assert not errors,errors
    print('OK 360px, 6 языков, клавиатура, два шага настройки, отмена и сброс. Рендер',seconds,channels,finite)
    browser.close()
