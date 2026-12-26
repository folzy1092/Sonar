"""Приложение работает на одном снимке, повтор не меняет выбранную вручную строку."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE","http://127.0.0.1:5274")
out = Path(sys.argv[1])
out.mkdir(parents=True,exist_ok=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),args=['--mute-audio'])
    page = browser.new_page(viewport={"width":1280,"height":720},reduced_motion='reduce')
    page.set_default_timeout(30000)
    errors=[]
    page.on('pageerror',lambda e:(errors.append(str(e)),print(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    page.goto(base+'/tests/studio/import.html',wait_until='domcontentloaded')
    page.wait_for_function("document.querySelectorAll('.row').length===100 || document.querySelector('.retry')")
    print('DOM',page.locator('.row').count(),'мс',round(page.evaluate('performance.now()-audit.begin')))
    assert page.locator('.row').count()==100, page.locator('body').inner_text()[:120]
    button=lambda name: page.get_by_role('button',name=name,exact=True)
    button('Дальше').first.click()
    assert page.locator('.row .num').first.inner_text()=='77'
    button('Выбрать версию').first.click()
    option=page.get_by_text('Far Hills — Northern Lights (Live)',exact=True).first
    option.wait_for()
    page.get_by_role('searchbox').fill('New search')
    assert not option.is_visible()
    page.get_by_role('searchbox').press('Enter')
    option.click()
    assert page.evaluate('audit.job.state.manual[76].ref')=='ym:42'
    page.screenshot(path=out/'page.png',animations='disabled')
    with page.expect_download() as response:
        button('Отчёт без личных данных (CSV)').click()
    data=Path(response.value.path()).read_text().splitlines()
    assert len(data)==10001 and data[77]=='77,missing,1,' and not any('PRIVATE' in s or ':' in s for s in data)
    for lang in ('de','uk','es','pl','en','ru'):
        page.set_viewport_size({'width':375,'height':800})
        page.evaluate("l=>audit.settings.set('general.language',l)",lang)
        assert page.evaluate('document.body.scrollWidth<=innerWidth'),lang
    button('Повторить для ненайденных').click()
    page.get_by_text('DEMO-RETRY',exact=False).wait_for()
    assert page.evaluate('audit.indices.length===6665 && !audit.indices.includes(76) && !audit.indices.includes(0)')
    button('Повторить для ненайденных').click()
    page.wait_for_function('audit.job.summary.matched===10000')
    assert page.evaluate("audit.job.state.manual[76].ref==='ym:42' && !audit.job.retryError")
    assert page.locator('.row').count()==50
    button('Дальше').first.click()
    button('Вернуть автовыбор').click()
    assert page.evaluate('audit.job.summary.missing.join()==="76"')
    assert not errors,errors
    print('OK 10 000, выбор 77, CSV, ошибка и повтор 6665, отмена, 6 языков')
    page.set_viewport_size({'width':1280,'height':720})
    page.evaluate('''async () => {
      audit.job.reset()
      audit.unavailable = true
      await audit.job.start('sppl:demo')
    }''')
    button('Продолжить импорт').click()
    page.get_by_text('DEMO-OFFLINE', exact=False).wait_for(timeout=5000)
    assert page.evaluate('audit.saved.tracks.length') == 10000
    page.evaluate('audit.unavailable=false')
    button('Продолжить импорт').click()
    page.get_by_text('Источник изменился. Проверь список перед импортом.').wait_for(timeout=5000)
    page.wait_for_function('!audit.job.running && audit.job.summary.checked===151')
    assert page.evaluate('audit.indices') == list(range(50,151))
    assert page.evaluate('audit.job.state.tracks[63].ref')=='sp:50000'
    assert page.evaluate('audit.job.state.tracks[64].ref===audit.job.state.tracks[2].ref')
    assert page.evaluate('audit.saved.rows.length===151')
    page.screenshot(path=out/'checkpoint.png',animations='disabled')
    assert not errors, errors
    print('M03: недоступный источник, повтор, изменённая страница, повторная строка и подбор 50–150')
    button('Проверить список').click()
    page.get_by_text('Уже в плейлисте',exact=True).first.wait_for(timeout=5000)
    assert page.evaluate('audit.preview.refs.filter(r=>r==="ym:102").length') == 1
    button('Оставить повторы из источника').click()
    assert page.evaluate('audit.job.review===null')
    button('Проверить список').click()
    page.wait_for_function('audit.preview.repeats===true')
    assert page.evaluate('audit.preview.refs.filter(r=>r==="ym:102").length') == 2
    assert page.get_by_text('Проверь совпадения — 1',exact=True).count()==1
    page.evaluate('audit.race=true')
    button('Добавить в этот плейлист').click()
    button('Проверить список').wait_for(timeout=5000)
    assert page.evaluate('!audit.created')
    page.evaluate('audit.race=false')
    button('Проверить список').click()
    button('Добавить в этот плейлист').click()
    button('История импорта').click(timeout=5000)
    assert page.evaluate('audit.kept && audit.created.join()===audit.preview.refs.join()')
    button('Отменить импорт').last.click()
    button('Назад').last.wait_for()
    page.keyboard.press('Escape')
    assert page.evaluate('!audit.undone')
    button('Отменить импорт').last.click()
    button('Отменить импорт').click()
    page.get_by_text('Edited manually',exact=True).wait_for(timeout=5000)
    assert page.evaluate('audit.undone') == 'prev'
    page.screenshot(path=out/'undo-conflict.png',animations='disabled')
    button('Закрыть').click()
    assert not errors, errors
    print('M04/M05: повторная сверка, подтверждение отмены, сохранение изменённой строки')
    browser.close()
