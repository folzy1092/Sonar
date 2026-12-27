"""J02, J03. Групповая правка, автопрокрутка и отмена в реальном компоненте очереди с тестовыми данными."""
import os, sys
from pathlib import Path
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=45000)
    page.evaluate("""() => {
        studio.setup()
        const p = fixture.player
        p.tracks = p.tracks.map(t=>({...t, available:true}))
        p.tracks[3] = {...p.tracks[1]}
        p.entryIds = p.order.map(i=>100+i)
        p.autoIndices = new Set()
        p.manualIndices = new Set([3])
        window.ordered = () => p.order.map(i=>p.entryIds[i])
        studio.queue()
    }""")
    root = page.locator('.pane')
    button = lambda name: root.get_by_role('button',name=name,exact=True)
    row = lambda n: root.locator(f'[data-queue-entry="{n}"] .row.queue')
    undo = page.locator('.toast .act').filter(has_text='Отменить')
    clock = root.locator('.remaining')
    page.evaluate("""() => {
        const p = fixture.player
        window.originalContext = p.context
        window.originalTracks = p.tracks
        p.context = 'wave'
    }""")
    from playwright.sync_api import expect
    expect(clock).to_have_text('Без ограничения по времени')
    page.evaluate("""() => {
        const p = fixture.player
        p.context = 'favorites'
        p.tracks = p.tracks.map((t,i)=>i===3 ? {...t, duration_ms:0} : t)
    }""")
    expect(clock).to_have_text('Длительность очереди неизвестна')
    page.evaluate("""() => {
        const p = fixture.player
        p.tracks = originalTracks
        p.context = originalContext
    }""")
    expect(clock).to_contain_text('В очереди ≈')
    root.screenshot(path=out/'remaining.png')
    first = page.evaluate('ordered()')
    def choose():
        button('Выбрать треки').click()
        row(101).click()
        row(103).click(modifiers=['Shift'])
        assert root.locator('.row.queue.selected').count()==3
    choose()
    root.screenshot(path=out/'actions.png')
    button('Убрать из очереди').click()
    assert page.evaluate('ordered().slice(0,2)')==[100,104]
    page.evaluate('fixture.player.pos=1;fixture.player.positionMs=23456')
    undo.click()
    assert page.evaluate('ordered().slice(0,6)')==[100,104,101,102,103,105]
    assert page.evaluate('fixture.player.positionMs')==23456
    assert page.evaluate('fixture.player.entryIds[Array.from(fixture.player.manualIndices)[0]]')==103
    choose()
    button('В конец очереди').click()
    assert page.evaluate('ordered().slice(-3)')==[101,102,103]
    undo.click()
    assert page.evaluate('ordered().slice(0,5)')==[100,104,101,102,103]
    choose()
    handle = button('Переместить выделенные треки').first
    handle.scroll_into_view_if_needed()
    b = handle.bounding_box()
    area = root.locator('[data-queue-scroll]').bounding_box()
    page.mouse.move(b['x']+b['width']/2,b['y']+b['height']/2)
    page.mouse.down()
    page.mouse.move(area['x']+area['width']/2,area['y']+area['height']-18,steps=12)
    page.wait_for_function("document.querySelector('.pane [data-queue-scroll]').scrollTop>360")
    page.mouse.move(area['x']+area['width']/2,area['y']+area['height']*.6)
    page.wait_for_function("document.querySelector('.pane [data-queue-entry]:is(.before,.after)')")
    page.mouse.up()
    page.wait_for_function('ordered().indexOf(101)>4')
    assert page.evaluate('ordered().slice(ordered().indexOf(101),ordered().indexOf(101)+3)')==[101,102,103]
    undo.click()
    assert page.evaluate('ordered().slice(0,5)')==[100,104,101,102,103]
    button('Выбрать треки').click()
    button('Очистить очередь').click()
    assert len(page.evaluate('ordered()'))==len(first)
    button('Очистить очередь?').click()
    assert page.evaluate('ordered()')==[100,104]
    undo.click()
    assert page.evaluate('ordered().slice(0,5)')==[100,104,101,102,103]
    button('Выбрать треки').click()
    button('Выбрать все').click()
    # Select-all includes history/current. Destructive edits require an entirely editable selection.
    expect(button('Убрать из очереди')).to_be_disabled()
    expect(button('Сохранить выбранные как плейлист')).to_be_enabled()
    button('Очистить очередь').click()
    assert len(page.evaluate('ordered()'))==len(first)
    button('Очистить очередь?').click()
    assert page.evaluate('ordered()')==[100,104]
    undo.click()
    assert page.evaluate('ordered().slice(0,5)')==[100,104,101,102,103]
    assert not errors,errors
    print('J02 J03 · duplicate range, remove, advance, move, scroll, drag, clear and undo OK')
    browser.close()
