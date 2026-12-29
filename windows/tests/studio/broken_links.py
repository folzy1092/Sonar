"""N08. Подбор источника по отметкам HTTP 404 с проверкой перед изменением."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect
from batch_fixture import populate

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.set_default_timeout(9000)
    def route(r):
        url=r.request.url
        if not url.startswith((base+'/','data:','blob:')): return r.abort()
        if urlsplit(url).path == '/src/lib/my-subscription.svelte.ts':
            response=r.fetch()
            src=response.text()
            marker='export const myQuotasOn = () => '
            assert marker in src
            return r.fulfill(response=response, body=src.replace(marker, marker+'(globalThis.testFree === true) || '))
        return r.continue_()
    page.route('**/*',route)
    page.add_init_script("""localStorage.setItem('sonar.removed_tracks',JSON.stringify(['sc:1','sc:2','sc:3','sc:100','ym:20']))""")
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    button=lambda name:page.get_by_role('button',name=name,exact=True)
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        populate(page)
        page.locator('#tracks .row.list').first.wait_for()
        page.screenshot(path=out/'alert.png',animations='disabled')
        overflow=button('Меню плейлиста')
        expect(page.get_by_text('Недоступные ссылки: 3',exact=True)).to_have_count(0)
        menu=page.locator('[role=menu]:visible')
        overflow.click()
        entry=menu.get_by_role('menuitem',name='Недоступные ссылки: 3',exact=True)
        expect(entry).to_be_visible()
        expect(overflow).to_have_attribute('aria-expanded','true')
        page.keyboard.press('Escape')
        expect(menu).to_have_count(0)
        expect(overflow).to_be_focused()
        # Repeated mouse click cancels the existing menu, does not open a second one.
        overflow.click()
        expect(entry).to_be_visible()
        overflow.click()
        expect(menu).to_have_count(0)
        # Open using keyboard and activate the original repair dialog via the overflow.
        overflow.press('Enter')
        expect(entry).to_be_visible()
        entry.press('Enter')
        modal=page.locator('dialog.playlist-dialog[open]')
        select=lambda text:modal.get_by_text(text,exact=True).first.click()
        modal.wait_for()
        assert run('log')==[]
        select('Подобрать другой источник')
        expect(modal.get_by_text('Нет подходящей записи',exact=True)).to_be_visible()
        assert run('log')==[]
        page.screenshot(path=out/'alternatives.png',animations='disabled')
        run("pinned['sc:2']='sc'")
        select('Применить')
        expect(modal.get_by_text('Готово: 1 · Ошибок: 2')).to_be_visible()
        assert run('log')==[['pin','sc:1','ym']],run('log')
        select('Повторить ошибки')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 1')).to_be_visible()
        assert run('log')==[['pin','sc:1','ym'],['pin','sc:2','ym']]
        page.keyboard.press('Escape')
        expect(modal).to_have_count(0)
        expect(overflow).to_be_focused()
        expect(page.get_by_text('Недоступные ссылки: 3',exact=True)).to_have_count(0)
        # Offline availability must change live, even when the menu is already open.
        overflow.click()
        expect(entry).to_be_enabled()
        run("async () => { (await import('/src/lib/offline.svelte.ts')).offline.on=true }")
        expect(entry).to_be_disabled()
        expect(menu.get_by_text('Недоступно в офлайне')).to_be_visible()
        run("async () => { (await import('/src/lib/offline.svelte.ts')).offline.on=false }")
        expect(entry).to_be_enabled()
        # Marking cleared hides the optional action, without changing regular actions.
        run("async () => { const {removedTracks}=await import('/src/lib/removed-tracks.svelte.ts'); for(const ref of ['sc:1','sc:2','sc:3'])removedTracks.mark(ref,false) }")
        expect(entry).to_have_count(0)
        expect(menu.get_by_role('menuitem',name='Экспорт')).to_be_visible()
        page.keyboard.press('Escape')
        expect(menu).to_have_count(0)
        # Same entry point for favorites, no module leak from previously opened own list.
        run("""async () => {
          const {removedTracks}=await import('/src/lib/removed-tracks.svelte.ts'); removedTracks.mark('sc:1',true)
          fixture.api.favorites=async()=>[{...fixture.player.tracks[0],ref:'sc:1'}]
          studio.router.go('playlist','favorites')
        }""")
        page.locator('#tracks .row.list').first.wait_for()
        expect(page.get_by_text('Недоступные ссылки: 1',exact=True)).to_have_count(0)
        overflow.click()
        one=menu.get_by_role('menuitem',name='Недоступные ссылки: 1',exact=True)
        expect(one).to_be_visible()
        one.click()
        expect(modal).to_be_visible()
        expect(modal.get_by_role('heading',name='Недоступные ссылки: 1')).to_be_visible()
        page.keyboard.press('Escape')
        expect(overflow).to_be_focused()
        # Ordinary tile context menu does not retain previous page's repair callback.
        run("layers.playlistMenu.openFav(80,90)")
        expect(menu).to_be_visible()
        expect(one).to_have_count(0)
        page.keyboard.press('Escape')
        # In a long Free list, repair is available only for unlocked occurrences.
        run("""async () => {
          window.testFree=true
          const {removedTracks}=await import('/src/lib/removed-tracks.svelte.ts'); removedTracks.mark('sc:1',false); removedTracks.mark('sc:100',false); removedTracks.mark('sc:501',true)
          const tracks=Array.from({length:501},(_,i)=>({...fixture.player.tracks[0],ref:'sc:'+(i+1),item_id:'key-'+i,cover_url:null}))
          const list={id:'pl_locked',name:'Проверка',tracks,track_count:tracks.length,hidden:false,duration_ms:600000,owner:null,collaborators:[],covers:[]}
          fixture.api.playlist=async()=>JSON.parse(JSON.stringify(list))
          studio.router.go('playlist',list.id)
        }""")
        page.get_by_role('heading',name='Проверка').wait_for()
        overflow.click()
        expect(one).to_be_disabled()
        expect(menu.get_by_text('За лимитом этого плейлиста')).to_be_visible()
        run("async () => { const {removedTracks}=await import('/src/lib/removed-tracks.svelte.ts'); removedTracks.mark('sc:1',true) }")
        two=menu.get_by_role('menuitem',name='Недоступные ссылки: 2',exact=True)
        expect(two).to_be_enabled()
        two.click()
        expect(modal.get_by_role('heading',name='Недоступные ссылки: 1')).to_be_visible()
        expect(modal.get_by_text('За лимитом этого плейлиста · 1 трек')).to_be_visible()
        page.keyboard.press('Escape')
        overflow.click()
        expect(two).to_be_visible()
        run("async () => { const {invalidateImportScope}=await import('/src/lib/import-scope.ts'); invalidateImportScope() }")
        expect(menu).to_have_count(0)
        expect(modal).to_have_count(0)
        assert not errors,errors
        print('N08 · 404, кандидат, устаревший выбор, повтор, отсутствие замены, исходная метка до прослушивания')
    finally:
        print(errors)
        if page.locator("dialog[open]").count():print(page.locator("dialog[open]").first.inner_text()[:440])
        browser.close()
