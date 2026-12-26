"""T01/T02. Настоящая палитра и переназначение, без регистрации клавиш в ОС."""
from pathlib import Path
import os
import sys
from playwright.sync_api import sync_playwright, expect

base=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5392')
out=Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)

with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
    page.set_default_timeout(7500)
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    run=page.evaluate
    run("""()=>{
      studio.setup()
      listFixture.api.recentTracks=async()=>[]
      listFixture.api.servicesList=async()=>[]
      listFixture.api.search=async()=>[]
      listFixture.api.searchMore=async()=>({artists:[],albums:[],playlists:[]})
      window.fire=(key,code)=>document.activeElement.dispatchEvent(new KeyboardEvent('keydown',
        {key,code,ctrlKey:true,bubbles:true,cancelable:true}))
    }""")
    key=page.keyboard.press
    box=page.locator('#quick-list')
    field=page.get_by_role('dialog',name='Быстрое окно').get_by_role('combobox')
    def item(k):
        return box.locator(f'[data-key="action:{k}"]')
    def shot(name):
        page.screenshot(path=out/(name+'.png'),animations='disabled')
    def combo(k):
        return page.locator(f'[data-hotkey="{k}"] .combo')
    def value(k):
        return run("k=>fixture.settings.get('hotkeys.map')[k]",k)
    key('Control+k')
    expect(field).to_be_focused()
    expect(item('toggle').locator('.sub')).to_contain_text(run('fixture.player.current.title'))
    expect(item('queue').locator('kbd')).to_have_text('Ctrl+Q')
    run('fixture.player.playing=true')
    expect(item('toggle').locator('.title')).to_have_text('Пауза')
    key('Alt+Enter')
    expect(box.get_by_text('Избранные действия')).to_be_visible()
    assert run("fixture.settings.get('hotkeys.favorites')")==['toggle']
    shot('pinned')
    key('Escape')
    expect(box).to_have_count(0)
    run("fire('л','')")
    expect(field).to_be_focused()
    expect(box.locator('[role=option]').first).to_have_attribute('data-key','action:toggle')
    field.fill('Пауза')
    expect(item('toggle')).to_have_count(1)
    item('toggle').locator('..').get_by_role('button',name='Убрать из избранных действий').click()
    assert run("fixture.settings.get('hotkeys.favorites')")==[]
    key('Escape')
    run("listFixture.settingsPanel.show('system','hotkeys')")
    combo('queue').click()
    key('Control+k')
    confirm=page.locator('[role=alertdialog]:not([inert])')
    expect(confirm).to_contain_text('Быстрое окно')
    expect(confirm).to_contain_text('Очередь')
    assert value('queue')=='Ctrl+KeyQ'
    shot('conflict')
    confirm.get_by_text('Отмена',exact=True).click()
    assert value('queue')=='Ctrl+KeyQ'
    combo('queue').click()
    run("fire('ф','Unidentified')")
    expect(combo('queue').locator('kbd').last).to_have_text('A')
    assert value('queue')=='Ctrl+KeyA'
    combo('lyrics').click()
    key('Control+q')
    assert value('lyrics')=='Ctrl+KeyQ'
    page.locator('[data-hotkey=queue] .undo').click()
    expect(confirm).to_contain_text('Текст песни')
    confirm.get_by_text('Переназначить',exact=True).click()
    expect(combo('queue').locator('kbd').last).to_have_text('Q')
    assert value('queue')=='Ctrl+KeyQ' and not value('lyrics')
    page.locator('[data-hotkey=lyrics] .undo').click()
    assert value('lyrics')=='Ctrl+KeyL'
    combo('queue').click()
    key('Control+0')
    assert value('queue')=='Ctrl+KeyQ'
    combo('queue').click()
    run("fire('н','KeyY')")
    assert value('queue')=='Ctrl+KeyY'
    run('listFixture.settingsPanel.close()')
    run('document.activeElement.blur()')
    key('Control+k')
    expect(item('queue').locator('kbd')).to_have_text('Ctrl+Y')
    shot('assigned')
    key('Escape')
    expect(box).to_have_count(0)
    run("listFixture.router.go('search')")
    search=page.locator('.bar .field input').first
    search.fill('поиск')
    key('Control+k')
    key('Control+y')
    expect(box).to_have_count(0)
    expect(search).to_be_focused()
    assert run("fire('н','KeyY')")
    assert run("fire('л','')")
    key('Space')
    expect(search).to_have_value('поиск ')
    for lang,w,h in [('en',1920,1080),('uk',1340,1240),('es',980,720),('de',1240,720),('pl',640,720)]:
        run('lang=>fixture.settings.set("general.language",lang)',lang)
        run('document.activeElement.blur()')
        page.set_viewport_size({'width':w,'height':h})
        key('Control+k')
        expect(box).to_be_visible()
        key('Alt+Enter')
        expect(box.locator('h3').first).not_to_have_text('Избранные действия')
        assert box.evaluate('n=>n.scrollWidth<=n.clientWidth+1')
        shot(lang)
        key('Alt+Enter')
        key('Escape')
        expect(box).to_have_count(0)
    # Системные команды от Tauri заменены на события тестового окна. Проверяем обе стороны:
    # снятие сочетаний при вводе и восстановление при уходе окна в фон.
    run("""() => {
      window.registrations=[]
      window.executed=[]
      listFixture.api.setHotkeys=async map=>{registrations.push(map); return []}
      fixture.settings.set('hotkeys.scope','global')
      listFixture.hotkeys.run=action=>executed.push(action)
      listFixture.hotkeys.init(fn=>{ window.nativeKey=fn; return ()=>{} })
    }""")
    page.wait_for_function('registrations.at(-1)?.like')
    run("nativeKey('like')")
    search.focus()
    page.wait_for_function('registrations.length>1 && !registrations.at(-1).like')
    run("nativeKey('like')")
    assert run('executed')==['like']
    run("window.dispatchEvent(new Event('blur'))")
    page.wait_for_function('registrations.at(-1)?.like')
    run("nativeKey('like')")
    assert run('executed')==['like','like']
    run("window.dispatchEvent(new Event('focus'))")
    page.wait_for_function('!registrations.at(-1).like')
    run('document.activeElement.blur()')
    page.wait_for_function('registrations.at(-1)?.like')
    assert not errors,errors
    browser.close()
print('T01/T02 OK')
