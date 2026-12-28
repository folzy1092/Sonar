"""L04–L06, реальные FullPlayer и LyricsView. Локальные тестовые строки, без сети и звука."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(10000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.goto(base + '/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    run = page.evaluate
    run('studio.setup()')
    page.wait_for_function("fixture.lyrics.ref === fixture.player.current.ref && fixture.lyrics.status !== 'loading'")
    run("""() => {
      const {player:p,lyrics:l}=fixture
      const audio = p.media
      Object.defineProperties(audio, {
        currentTime:{value:12, writable:true}, duration:{value:120}, src:{value:'test'}, readyState:{value:4}
      })
      p.rateSource={el:audio,ref:p.current.ref}
      p.durationMs=120000
      p.seek=Object.getPrototypeOf(p).seek.bind(p)
      window.jump = time => {
        audio.currentTime=time
        for(const e of ['seeking','seeked','timeupdate']) audio.dispatchEvent(new Event(e))
      }
      window.showLines = synced => {
        l.ref=p.current.ref
        l.status='ready'
        l.data={source:'sonar',isSynced:synced,lines:Array.from({length:40},(_,i)=>({
          time:synced?i*3:0,duration:3,text:[9,20,31].includes(i)?'Припев':'Строка '+(i+1), isBackground:false
        }))}
      }
      l.view='both'
      l.offset=0
      showLines(true)
      l.open()
    }""")
    full = page.locator('.fs .lyrics')
    scroller = full.locator('.scroller')
    bar = full.locator('.reading-tools')
    def button(label):
        return bar.get_by_role('button',name=label,exact=True)
    def row(i):
        return full.locator(f'[data-line="{i}"]')
    def settle():
        run('() => new Promise(done => requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(null)))))')
    def shot(name):
        settle()
        page.screenshot(path=out/(name+'.png'),animations='disabled')
    def check_match(i):
        settle()
        assert full.locator('.match').get_attribute('data-line')==str(i)
        line = row(i).bounding_box()
        viewport = scroller.bounding_box()
        assert viewport['y']<=line['y']<viewport['y']+viewport['height']-line['height'],(line,viewport)
    full.locator('.active[data-line="4"]').wait_for()
    shot('both')
    run('''() => {
      const l = fixture.lyrics
      l.mode='words'
      l.animation='normal'
      l.data={source:'sonar',isSynced:true,lines:['A','B','C','D'].map((text,i)=>({
        time:i===3?16:10,duration:6,text,agent:['v1','v2'][i],isBackground:i===2,
        words:[{text,time:i===0?13:10,duration:i===0?3:6,hasSpaceAfter:false,isBackground:i===2}]
      }))}
    }''')
    settle()
    def voices():
        return full.locator('.line.active[data-line]').evaluate_all(
            "rows=>rows.map(el=>el.querySelector('.w').style.getPropertyValue('--p'))")
    assert voices()==['0.0000','0.3333','0.3333'],voices()
    run('jump(14.5)')
    settle()
    assert voices()==['0.5000','0.7500','0.7500'],voices()
    shot('voices')
    for target in (16, 11, 0):
        run('t=>jump(t)',target)
        settle()
        assert len(voices())=={16:1,11:3,0:0}[target]
        stale = full.locator('.line:not(.active) .w[style]').evaluate_all("nodes=>nodes.filter(n=>n.style.length).map(n=>n.outerHTML)")
        assert not stale,(target,stale)
    run('showLines(true);jump(12)')
    full.locator('.active[data-line="4"]').wait_for()
    button('Найти в тексте').click()
    field = bar.get_by_role('searchbox')
    field.fill('припев')
    check_match(9)
    field.press('Enter')
    check_match(20)
    field.press('Shift+Enter')
    check_match(9)
    button('Предыдущее совпадение').click()
    check_match(31)
    assert run('fixture.player.media.currentTime')==12
    shot('search')
    field.fill('иное')
    bar.get_by_text('Не найдено').wait_for()
    field.press('Escape')
    full.locator('[data-line="4"]').wait_for()
    scroller.hover()
    page.mouse.wheel(0,520)
    button('К текущей строке').wait_for()
    page.wait_for_timeout(300)
    before=scroller.evaluate('s=>s.scrollTop')
    run("fixture.player.playing=true; jump(84)")
    page.wait_for_timeout(2800)
    assert abs(before-scroller.evaluate('s=>s.scrollTop')) < 2
    shot('reading')
    button('К текущей строке').click()
    settle()
    assert scroller.evaluate('s=>s.scrollTop')>before
    button('Повтор фрагмента').click()
    row(28).click()
    row(29).click()
    assert not run('!!fixture.player.lyricLoop')
    shot('select')
    button('Повторять').click()
    assert run('fixture.player.lyricLoop.startMs')==84000
    assert run('fixture.player.lyricLoop.endMs')==90000
    run('jump(89.8)')
    assert run('fixture.player.media.currentTime')==89.8
    run('jump(90.1)')
    assert run('fixture.player.media.currentTime')==84
    button('Остановить повтор').click()
    assert not run('!!fixture.player.lyricLoop')
    run('fixture.player.playing=false; showLines(false)')
    full.locator('.plain').wait_for()
    scroller.evaluate('s=>s.scrollTop=340')
    button('Найти в тексте').click()
    field.fill('Припев')
    field.press('Enter')
    check_match(20)
    shot('plain')
    button('Вернуться к чтению').click()
    settle()
    assert abs(340-scroller.evaluate('s=>s.scrollTop'))<2
    assert not button('Повтор фрагмента').count()
    for lang, width, height in [('en',1920,1080),('de',1240,720),('pl',1340,1240),('uk',1280,720),('es',980,720)]:
        page.set_viewport_size({'width':width,'height':height})
        run('lang=>fixture.settings.set("general.language",lang)',lang)
        if lang=='de':
            run("fixture.settings.set('appearance.font_size', 32)")
        settle()
        bar.get_by_role('button').first.click()
        field.fill('припев')
        check_match(9)
        assert bar.evaluate('n=>n.scrollWidth<=n.clientWidth+1')
        assert field.get_attribute('placeholder')!='Найти в тексте'
        shot(lang)
        field.press('Escape')
        run("fixture.settings.set('appearance.font_size',16)")
    assert not errors, errors
    browser.close()
print('L03–06 OK')
