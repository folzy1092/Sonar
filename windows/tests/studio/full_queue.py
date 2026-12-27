"""I06–07. Жесты на обложке и тексте, системный возврат и разворот окна с очередью."""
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
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce', has_touch=True)
    errors = []
    page.set_default_timeout(8000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.on('pageerror',lambda e:errors.append(str(e)))
    run = page.evaluate
    touch = page.context.new_cdp_session(page)
    fs = page.locator('.fs')
    art = fs.locator('.col > .art')
    lyrics = fs.locator('.lyrics-col')
    queue = fs.locator('[data-queue-scroll]')
    open_queue = fs.locator('.show-queue')
    def gesture(target, dx, dy, cancel=False):
        box = target.bounding_box()
        x = box['x'] + box['width']/2
        y = box['y'] + box['height']/2
        for n in range(5):
            point = dict(x=x+dx*n/4, y=y+dy*n/4, id=1)
            touch.send('Input.dispatchTouchEvent',dict(type='touchStart' if n==0 else 'touchMove',touchPoints=[point]))
        touch.send('Input.dispatchTouchEvent',dict(type='touchCancel' if cancel else 'touchEnd',touchPoints=[]))
    def back():
        run("""() => {for (const type of ['pointerdown','mousedown','mouseup'])
          window.dispatchEvent(new PointerEvent(type,{button:3,cancelable:true}))}""")
    state = '() => [fixture.lyrics.view, fixture.player.pos, fixture.player.positionMs, fixture.player.order, fixture.music]'
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        run("""() => {
          studio.setup()
          const p = fixture.player
          layers.account.checked=true
          fixture.settings.verifiedProfileStamp=()=> 'synthetic'
          p.snapAccount='local'
          p.snapScope='synthetic'
          p.context='favorites'
          p.entryIds = p.order.map(i=>1000+i)
          window.actions = []
          p.command = async name=>actions.push(name)
        }""")
        trigger = page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер')
        trigger.click()
        fs.locator('.art img.loaded').wait_for()
        run("""() => {
          const l = fixture.lyrics
          l.ref=fixture.player.current.ref
          l.data = {source:'sonar',isSynced:true,lines:Array.from({length:32},(_,i)=>({
            time:5*i,duration:4,text:'Строка '+i,isBackground:false}))}
          l.status='ready'
          l.view='both'
        }""")
        lyrics.wait_for()
        page.wait_for_timeout(450)
        original = run(state)
        gesture(lyrics, -96, -95)
        gesture(art, -90, 90)
        gesture(art, -112, 0, cancel=True)
        assert run('actions')==[]
        assert queue.count()==0 and lyrics.is_visible()
        gesture(art, -110, 5)
        gesture(art, 115, 0)
        page.wait_for_function('actions.length===2')
        assert run('actions')==['next','prev']
        gesture(art, 0, -110)
        expect(queue).to_be_focused()
        run('window.selected=document.activeElement')
        for i,(width,height) in enumerate([(1280,720),(1340,1240),(1240,820),(1920,1080),(800,960),(520,780),(1280,720)]):
            page.set_viewport_size(dict(width=width,height=height))
            run("""i=>{
              fixture.settings.set('appearance.surface', i%2?'monolith':'classic')
              fixture.settings.set('general.language', i%2?'de':'ru')
              document.querySelector('.fs').style.setProperty('--fs',i===3?'1.5':'1')
            }""",i)
            page.wait_for_timeout(300)
            assert run('document.activeElement===window.selected')
            assert run(state)==original
            assert fs.count()==1 and queue.count()==1 and queue.is_visible()
            rect=queue.bounding_box()
            assert rect['width']>300 and rect['y']>0 and rect['y']+rect['height']<=height, rect
            if width>=800:
                a=art.bounding_box()
                assert a['x']+a['width']<=rect['x'], (a,rect)
            page.screenshot(path=out/f'queue-{width}.png',animations='disabled')
        shelf = queue.get_by_role('button',name='Мои очереди')
        shelf.click()
        queue.get_by_role('textbox',name='Название очереди').fill('Проверка фокуса')
        page.screenshot(path=out/'shelf-1280.png',animations='disabled')
        back()
        expect(shelf).to_be_focused()
        expect(queue.locator('.shelf')).to_have_count(0)
        select = queue.get_by_role('button',name='Выбрать треки')
        select.click()
        queue.get_by_role('button',name='Очистить очередь',exact=True).click()
        back()
        expect(queue.get_by_role('button',name='Очистить очередь',exact=True)).to_be_visible()
        page.keyboard.press('Escape')
        expect(select).to_be_focused()
        fs.locator('.large-cover').click()
        expect(fs.locator('.quiet-player button.play')).to_be_focused()
        back()
        expect(fs.locator('.large-cover')).to_be_focused()
        expect(queue).to_be_visible()
        back()
        expect(open_queue).to_be_focused()
        expect(lyrics).to_be_visible()
        open_queue.press('Enter')
        expect(queue).to_be_focused()
        page.keyboard.press('Escape')
        expect(open_queue).to_be_focused()
        expect(lyrics).to_be_visible()
        assert run(state)==original
        assert run('actions')==['next','prev']
        gesture(art, 0, 96)
        expect(fs).to_have_count(0)
        expect(trigger).to_be_focused()
        assert not errors, errors
        print('I06/07 диагонали, отмена, горизонталь/вертикаль, Back, Escape, фокус и одна сессия в 7 размерах OK')
    finally:
        print(errors)
        browser.close()
