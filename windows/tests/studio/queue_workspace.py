"""J04–06. Реальные окно очереди и IndexedDB в изолированном профиле с синтетическими треками."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    run = page.evaluate
    root = page.locator('.pane')
    button = lambda name: root.get_by_role('button', name=name, exact=True)

    def prepare():
        page.goto(base+'/tests/studio/screens.html', wait_until='commit')
        page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=90000)
        run("""async () => {
            studio.setup()
            const {account}=await import('/src/lib/account.svelte.ts')
            account.checked=true
            fixture.settings.verifiedProfileStamp=()=> 'synthetic'
            window.p=fixture.player
            p.tracks=p.tracks.map((t,i)=>({...t, available:true, duration_ms:180000}))
            p.tracks[3]={...p.tracks[1]}
            p.entryIds=p.order.map(i=>100+i)
            p.manualIndices=new Set([3])
            p.autoIndices=new Set([39])
            p.context='favorites'
            p.contextTitle='Лето'
            p.snapAccount='local'
            p.snapScope='synthetic'
            p.startedAt=0
            window.recorded=[]
            fixture.api.recordPlay=async item=>recorded.push(item)
            fixture.api.offlineState=async()=>false
            fixture.api.cacheTracks=async()=>{}
            fixture.api.savePlayerState=async()=>{}
            window.state=()=>JSON.stringify([p.context,p.contextTitle,p.order,p.pos,p.positionMs,p.shuffle,p.repeat,Array.from(p.manualIndices),Array.from(p.autoIndices)])
            studio.queue()
        }""")
        expect(button('Мои очереди')).to_be_visible()

    def remember(name):
        field = root.get_by_role('textbox', name='Название очереди')
        field.fill(name)
        expect(button('Сохранить')).to_be_enabled()
        if name=='С закреплениями':
            button('Сохранить').click()
        else:
            field.press('Enter')
        expect(field).to_have_value('')

    prepare()
    page.screenshot(path=out/'j04.png', animations='disabled')
    button('Мои очереди').click()
    run("p.order=[2,1,3,0,...p.order.slice(4)];p.pos=2;p.repeat='all';p.shuffle=true;p.positionMs=65000")
    one = run('state()')
    remember('Летний вечер')
    run("p.order=p.tracks.map((_,i)=>i);p.shuffle=false;p.pos=1;p.positionMs=27000;p.context='queue';p.contextTitle=null")
    two = run('state()')
    remember('Дорога')
    page.screenshot(path=out/'saved.png', animations='disabled')
    prepare()
    for name, expected in [('Летний вечер', one), ('Дорога', two), ('Летний вечер', one)]:
        button('Мои очереди').click()
        root.get_by_text(name, exact=True).click()
        expect(root.get_by_role('textbox',name='Название очереди')).to_have_count(0)
        assert run('state()')==expected, run('state()')
        assert run('!p.playing && !recorded.length && !p.startedAt')
    run("p.hiddenQueue=true")
    expect(button('Мои очереди')).to_have_count(0)
    assert not run("p.remember('Закрытая')")
    run("p.hiddenQueue=false")
    button('Мои очереди').click()
    button('Удалить очередь «Дорога»?').click()
    page.get_by_role('button', name='Отмена', exact=True).last.click()
    expect(root.get_by_text('Дорога', exact=True)).to_be_visible()
    button('Удалить очередь «Дорога»?').click()
    page.get_by_role('button', name='Удалить', exact=True).last.click()
    expect(root.get_by_text('Дорога', exact=True)).to_have_count(0)
    assert not errors, errors
    print('J04 · two queues, reopen after restart, order with duplicates, shuffle, pause, no additional play, cancel/delete')
    button('Мои очереди').click()
    run("""() => {
        p.context='wave'
        p.order=p.tracks.map((_,i)=>i)
        p.pos=0
        p.shuffle=false
        p.repeat='one'
        p.entryIds=p.order.map(i=>100+i)
        p.lastEntryId=Math.max(...p.entryIds)
        p.tracks=p.tracks.map((row, i)=>({...row, album:{ref:i<3?'a':'b', title:'Тест'}}))
        window.requests=0
        fixture.api.wavePortion=async()=> ++requests===1
          ? new Promise(resolve=>window.respond=()=>resolve([{...p.current,ref:'sc:99991'}]))
          : [{...p.current,ref:'sc:99992'}]
        window.more=studio.wave.more()
    }""")
    page.wait_for_function("typeof respond==='function'")
    def insert(i, name):
        row = root.locator(f'[data-queue-entry="{i}"] .row.queue')
        row.click(button='right')
        item = page.get_by_role('menuitem', name=name, exact=True)
        expect(item).to_be_visible()
        if name=='После этого альбома':
            page.screenshot(path=out/'plan.png', animations='disabled')
        item.click()
    insert(105, 'После этого альбома')
    assert run('p.order.slice(0,6)') == [0,1,2,5,3,4]
    assert run("p.repeat==='one' && p.manualIndices.has(5) && p.order.length===40")
    run('respond(); more')
    assert run("requests===2 && p.order.length===41 && p.tracks.at(-1).ref==='sc:99992'")
    insert(107, 'После ручных')
    assert run('p.order.slice(0,7)') == [0,1,2,5,3,7,4]
    insert(103, 'Следующим')
    assert run('p.order.slice(0,7)') == [0,3,1,2,5,7,4]
    assert run('p.entryIds[p.order[1]]===103 && p.order.length===41 && p.positionMs===65000')
    assert not errors, errors
    print('J05 · exact occurrence, album and manual placement, repeat one, delayed Mix response')
    run("p.repeat='off'; p.context='favorites'")
    button('Выбрать треки').click()
    root.locator('[data-queue-entry="103"] .row.queue').click()
    root.locator('[data-queue-entry="101"] .row.queue').click()
    button('Закрепить перед перемешиванием').click()
    expect(root.locator('.queue-pin')).to_have_text(['1','2'])
    shuffle = lambda on: page.get_by_role('button',name='Перемешивание: ' + ('вкл' if on else 'выкл'),exact=True).first.click()
    shuffle(False)
    assert run('p.shuffle && p.positionMs===65000 && p.order.length===41')
    original = run('p.order.slice()')
    assert original[:3]==[0,3,1]
    page.screenshot(path=out/'pins.png', animations='disabled')
    run("p.addToQueue([{...p.current, ref:'sc:99000'}],false)")
    shuffle(True)
    shuffle(False)
    assert run('p.order.filter(i=>i!==41)')==original
    assert run("p.positionMs===65000 && p.pinRanks.get(103)===1 && p.pinRanks.get(101)===2")
    run("p.removeUpcoming(p.order.indexOf(41)-1)")
    assert run('p.order.slice()')==original
    run("fixture.settings.mirror('general.restore', 'none')")
    assert run("p.snapshotBody('local', 9)===null")
    run("fixture.settings.mirror('general.restore', 'queue')")
    snapshot = run("JSON.stringify(p.snapshotBody('local', 9))")
    assert run('p.snapshotBody("local", 9).pinned_indices')==[3,1]
    button('Мои очереди').click()
    remember('С закреплениями')
    prepare()
    button('Мои очереди').click()
    root.get_by_text('С закреплениями', exact=True).click()
    expect(root.locator('.queue-pin')).to_have_text(['1','2'])
    assert run('p.order.slice()')==original
    # Имитация загрузки той же строки из хранилища при старте плеера.
    run("""async raw => {
        const {parseSnapshot}=await import('/src/player/snapshot.ts')
        p.resetQueueAudio()
        await p.applySnapshot(parseSnapshot(raw,'local'),'queue')
    }""", snapshot)
    assert run('p.order.slice()')==original
    expect(root.locator('.queue-pin')).to_have_text(['1','2'])
    assert run('p.pinRanks.get(p.entryIds[3])===1 && p.pinRanks.get(p.entryIds[1])===2')
    button('Выбрать треки').click()
    root.locator('[data-queue-entry] .row.queue').first.click()
    button('Снять закрепление треков').click()
    expect(root.locator('.queue-pin')).to_have_text(['1'])
    assert run('p.pinRanks.get(p.entryIds[1])===1 && !p.pinRanks.has(p.entryIds[3])')
    assert not errors, errors
    print('J06 · pins across repeated shuffle, append/remove, named and startup restore, unpin a duplicate')
    browser.close()
