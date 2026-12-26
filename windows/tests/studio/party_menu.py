"""G06. Окно приложения, меню очереди и два вхождения одной песни. Локальный тестовый профиль."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(45000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e: (errors.append(str(e)),print('pageerror',e)))
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    run = page.evaluate
    run("""() => {
      studio.setup()
      const {player:p,settings:s}=fixture
      s.set('general.similar_autoplay',false)
      s.set('audio.blend',false)
      const [a,b,c,d]=p.tracks
      p.tracks=[a,b,c,b,d]
      p.order=[0,1,2,3,4]
      p.entryIds=[10001,10002,10003,10004,10005]
      p.saveState=()=>{}
      p.durationMs=180000
      studio.queue()
    }""")
    rows = page.locator('.pane .row.queue')
    rows.nth(4).wait_for()
    page.locator("button.blend").click()
    action = page.locator(".party-action")
    action.click()
    page.wait_for_function("fixture.player.context?.startsWith('party:')")
    page.keyboard.press("Escape")

    def order():
        return run("fixture.player.order.map(i=>fixture.player.entryIds[i])")

    def item(text):
        return page.get_by_role('menuitem',name=text,exact=True)

    assert order() == [10001,10002,10003,10004,10005]
    assert run('fixture.player.positionMs') == 63000
    rows.nth(3).click(button='right')
    item('Следующим').wait_for()
    page.screenshot(path=out/'select-second.png',animations='disabled')
    item('Следующим').click()
    assert order() == [10001,10004,10002,10003,10005], order()
    page.wait_for_function("document.querySelectorAll('.pane .row.queue')[1]?.innerText.includes('Добавлено вручную')", timeout=6000)
    rows.nth(1).click(button='right')
    item('Следующим').click()
    assert order() == [10001,10004,10002,10003,10005], order()
    page.screenshot(path=out/'promoted-second.png',animations='disabled')
    rows.nth(2).click(button='right')
    item('Следующим').wait_for()
    run('fixture.player.removeUpcoming(1,10002)')
    item('Следующим').click()
    assert order() == [10001,10004,10003,10005], order()
    print('G06: выбран второй дубль, повторный выбор не удваивает. Устаревшее меню не воскрешает удалённый.')
    run("fixture.player.blend.phase='prerolling'")
    rows.nth(1).click(button='right')
    page.get_by_role('menu').last.wait_for()
    assert not item('Убрать из очереди').count() and not item('Следующим').count()
    note = page.get_by_text('Трек уже участвует в переходе.', exact=True)
    assert note.is_visible()
    assert note.evaluate('el=>el.scrollWidth<=el.clientWidth+1 && el.scrollHeight<=el.clientHeight+1')
    assert note.evaluate('el=>getComputedStyle(el.parentElement).opacity') == '1'
    page.screenshot(path=out/'protected.png',animations='disabled')
    page.keyboard.press('Escape')
    rows.nth(3).click(button='right')
    item('Следующим').click()
    assert order() == [10001,10004,10005,10003]
    run("fixture.player.blend.phase='idle'")
    rows.nth(1).click(button='right')
    item('Убрать из очереди').click()
    assert order() == [10001,10005,10003]
    assert not errors, errors
    print('G06: нельзя удалить принятую B. Следующая вставка стоит за ней. В idle удаление разрешено.')
    browser.close()
