"""WIN-A07. Колесо над громкостью, заголовок очереди и 100 локальных пресетов."""
from pathlib import Path
import os
import sys
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)


def check_volume(page):
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=90000)
    run=page.evaluate
    run("""()=>{
        studio.setup()
        studio.updater.auto=async()=>{}
        const {player:p,settings:s}=fixture
        Object.assign(window,{p,s})
        p.volume=.57
        p.context='playlist:demo'
        p.contextTitle='Вечерняя подборка '+ 'НаВерхнейПалубе'.repeat(18)
        p.entryIds=p.order.map(n=>n+6)
        s.set('queue.show',true)
        s.set('queue.position','bottom')
        s.set('appearance.animations',false)
        studio.router.go('player')
        window.sound=()=>[p.volume,p.speedTarget,p.playing,p.current.ref,fixture.music]
    }""")
    volume=page.locator('.panel.volume input')
    volume.wait_for()
    start=run('sound()')
    scroll='document.querySelector("main > .scroll").scrollTop'
    run(scroll+'=0')
    volume.hover()
    top=run(scroll)
    page.mouse.wheel(0,220)
    page.wait_for_function('n=>'+scroll+'>n',arg=top)
    assert run('sound()')==start
    volume.press('ArrowRight')
    assert abs(run('p.volume')-.58)<1e-6
    volume.press('ArrowLeft')
    assert abs(run('p.volume')-.57)<1e-6
    page.screenshot(path=out/'scrolled.png')
    run("studio.router.go('home')")
    page.locator('.player-slot .vol .ico').click()
    mini=page.locator('.player-slot .vol input')
    mini.hover()
    page.mouse.wheel(0,-220)
    page.wait_for_timeout(150)
    assert run('sound()')==start
    mini.press('ArrowLeft')
    assert abs(run('p.volume')-.56)<1e-6
    mini.press('ArrowRight')
    page.locator('.player-slot .vol .ico').click()
    run("studio.router.go('player')")
    print('Volume wheel, vertical scroll, keyboard OK')
    queue=page.locator('section[data-queue-scroll]')
    for position in ['bottom','left','right']:
        run("p=>s.set('queue.position',p)",position)
        page.wait_for_function("p=>!!document.querySelector('.q-'+p)",arg=position)
        queue.locator('.chip').focus()
        page.wait_for_timeout(180)
        bounds=queue.evaluate("""q=>{
            const chip=q.querySelector('.chip').getBoundingClientRect()
            const box=q.getBoundingClientRect()
            const next=q.querySelector('.queue-tools,.rows').getBoundingClientRect()
            return [Math.round(chip.left-box.left), Math.round(box.right-chip.right), Math.round(next.top-chip.bottom),
                    q.scrollWidth-q.clientWidth]
        }""")
        print(position,bounds)
        page.screenshot(path=out/f'queue-{position}.png')
        assert min(bounds[:3]) >= -1 and bounds[-1]<=1,bounds


def check_catalog(page):
    page.goto(base+'/tests/community-eq/fixture.html?hundred',wait_until='commit')
    page.wait_for_function('window.fixture?.settingsPanel',timeout=90000)
    page.evaluate("fixture.settingsPanel.show('community','community-home')")
    category=page.locator('.categories .category')
    category.wait_for()
    assert page.evaluate('fixture.requests.length')==0
    category.press('Enter')
    rows=page.locator('.catalog [data-preset-id]')
    expect(rows).to_have_count(24)
    for count in [48,72,96,100]:
        more=page.get_by_role('button',name='Показать еще пресеты')
        more.press('Enter')
        expect(rows).to_have_count(count)
    expect(rows.nth(96).locator('.add-copy')).to_be_focused()
    assert rows.evaluate_all("els=>els.map(x=>x.dataset.presetId)")==[f'row-{i}' for i in range(100)]
    assert page.evaluate("fixture.requests.length===5 && fixture.requests.every(r=>r.method==='GET')")
    for width in [1280,840,720]:
        page.set_viewport_size({'width':width,'height':720})
        rows.last.scroll_into_view_if_needed()
        page.wait_for_timeout(160)
        page.screenshot(path=out/f'eq-{width}.png')
        assert rows.evaluate_all('els=>els.every(e=>e.scrollWidth<=e.clientWidth+1)')
    last=rows.last.locator('.add-copy')
    last.press('Enter')
    expect(last).to_have_attribute('aria-disabled','true')
    assert page.evaluate("fixture.eq.gains.every(x=>x===0)")
    page.locator('.community-eq .back').press('Enter')
    expect(category).to_be_visible()
    expect(rows).to_have_count(0)
    assert page.evaluate("fixture.requests.length") == 5
    print('Community EQ 100 rows in five pages, no duplicate, keyboard copy and back OK')


with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    for check in (check_catalog,check_volume):
        page=browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
        page.set_default_timeout(15000)
        errors=[]
        page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
        page.on('pageerror',lambda e:errors.append(str(e)))
        try:
            check(page)
            assert not errors,errors
        except Exception:
            page.screenshot(path=out/f'{check.__name__}-fail.png')
            print(errors)
            raise
        finally:
            page.close()
    browser.close()
