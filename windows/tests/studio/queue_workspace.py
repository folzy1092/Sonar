"""J04. Реальные окно очереди и IndexedDB в изолированном профиле с синтетическими треками."""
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
    browser.close()
