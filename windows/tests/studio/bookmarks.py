"""I08. Реальный seek по закладке текущей деки без открытия внешних источников."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright,expect

base=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274')
assert urlsplit(base).hostname=='127.0.0.1'
out=Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        run("""()=>{
          studio.setup()
          layers.account.checked=true
          fixture.settings.verifiedProfileStamp=()=> 'test'
          const p=fixture.player
          const el=p.media
          Object.defineProperties(el,{currentTime:{value:63,writable:true},duration:{value:120},src:{value:'test'},readyState:{value:4}})
          p.entryIds=p.order.map(i=>i+1)
          p.rateSource={el,ref:p.current.ref}
          p.positionMs=63000
          p.durationMs=120000
          p.seek=Object.getPrototypeOf(p).seek.bind(p)
          fixture.lyrics.open()
        }""")
        dlg=page.locator('dialog.bookmarks')
        button=lambda name:dlg.get_by_role('button',name=name,exact=True)
        def show():
            page.locator('.g-btn.more').first.click()
            page.get_by_role('menuitem',name='Закладки трека',exact=True).click()
            dlg.wait_for()
        page.locator('.g-btn.more').first.click()
        page.get_by_role('menuitem',name='Настроение трека',exact=True).wait_for()
        page.screenshot(path=out/'menu.png',animations='disabled')
        page.get_by_role('menuitem',name='Закладки трека',exact=True).click()
        dlg.get_by_role('textbox').fill('Припев')
        button('Добавить закладку').click()
        expect(dlg.get_by_text('Припев',exact=True)).to_be_visible()
        page.screenshot(path=out/'saved.png',animations='disabled')
        page.keyboard.press('Escape')
        run('fixture.player.seek(1000)')
        show()
        button('Перейти к 1:03').click()
        dlg.wait_for(state='hidden')
        assert run('fixture.player.media.currentTime===63 && !fixture.player.playing')
        run("fixture.player.seek(13000);fixture.player.via={ref:'ym:2',service:'ym',from:'sc',reason:'failed'};fixture.player.durationMs=121000")
        show()
        button('Перейти к 1:03').click()
        expect(button('Привязать')).to_be_visible()
        assert run("fixture.player.media.currentTime===13")
        page.screenshot(path=out/'bind.png',animations='disabled')
        button('Отмена').click()
        button('Перейти к 1:03').click()
        button('Привязать').click()
        dlg.wait_for(state='hidden')
        assert run("fixture.player.media.currentTime===63")
        show()
        button('Удалить').click()
        expect(dlg.get_by_text('Удалить закладку?',exact=True)).to_be_visible()
        button('Отмена').click()
        button('Удалить').click()
        button('Удалить').click()
        expect(dlg.get_by_text('Закладок пока нет',exact=True)).to_be_visible()
        run("layers.account.sessionGeneration++")
        dlg.wait_for(state='hidden')
        assert not errors,errors
        print('I08 · удержание позиции, текущая дека, другой источник, явная привязка, удаление, смена сессии')
    finally:
        print(errors)
        browser.close()
