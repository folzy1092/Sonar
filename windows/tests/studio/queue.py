"""Две одинаковые строки и их меню в реальном компоненте очереди с тестовыми данными."""
import os
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(90000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate("""async () => {
        studio.setup()
        const {player:p,settings:s} = fixture
        s.set('general.similar_autoplay',true)
        const [a,x,b] = p.tracks
        p.tracks = [a,b]
        p.order = [0,1]
        p.entryIds = [10001,10002]
        await p.addToQueue([x],false,true)
        await p.addToQueue([x],true)
        await p.addToQueue([a],false)
        studio.queue()
    }""")
    root = page.locator('.pane')
    rows = root.locator('.row.queue')
    rows.nth(4).wait_for()
    assert root.locator('[aria-current="true"]').count() == 1
    assert 'Добавлено вручную' in rows.nth(1).inner_text()
    assert 'Похожее' in rows.nth(4).inner_text()
    after = page.evaluate("""() => {
        const p = fixture.player
        const id = p.entryIds[p.order[1]]
        p.dropAuto()
        return [p.order.length, p.entryIds[p.order[1]]===id, p.manualIndices.size]
    }""")
    assert after == [4, True, 2], after
    page.wait_for_function("document.querySelectorAll('.pane .row.queue').length===4")
    # Пока меню открыто, сдвигаем запись. Экран должен убрать именно выбранное вхождение.
    rows.nth(1).click(button='right')
    item = page.get_by_text('Убрать из очереди', exact=True)
    item.wait_for()
    saved = page.evaluate("""async () => {
        const p = fixture.player
        const id = p.entryIds[p.order[1]]
        await p.addToQueue([p.current],true)
        return [id,p.entryIds[p.order[1]]]
    }""")
    item.click()
    page.wait_for_function('id=>!fixture.player.entryIds.includes(id)',arg=saved[0])
    assert page.evaluate('id=>fixture.player.entryIds.includes(id)',saved[1])
    previous, current, removed = page.evaluate("""async () => {
        const p = fixture.player
        const track = p.current
        await p.addToQueue([track,track,track], false, true)
        p.pos = p.order.length - 2
        const [i,j] = p.order.slice(-3)
        p.dropAuto()
        return [p.autoIndices.has(i),p.inAuto,p.order.length===p.pos+1]
    }""")
    assert previous and current and removed
    assert not errors, errors
    print('Две одинаковые строки, одно выделение, сохранение ручной вставки и удаление по ID прошли')
    browser.close()
