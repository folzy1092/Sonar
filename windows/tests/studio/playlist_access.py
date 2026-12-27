"""SVC-02. Локальный стенд с включённым тестовым пределом Free, без аккаунта и внешней сети."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    errors = []
    external = []
    page.on('pageerror', lambda error: errors.append(str(error)))

    def route(r):
        url = r.request.url
        if not url.startswith((base+'/', 'data:', 'blob:')):
            external.append(urlsplit(url).hostname)
            return r.abort()
        if urlsplit(url).path == '/src/lib/my-subscription.svelte.ts':
            response = r.fetch()
            # Только для синтетического списка. Остальные права не меняются.
            src = response.text()
            marker = 'export const myQuotasOn = () => '
            assert marker in src
            return r.fulfill(response=response, body=src.replace(marker, marker+'(globalThis.listFixture?.library.version, globalThis.testFree !== false) || '))
        return r.continue_()

    page.route('**/*', route)
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""async () => {
        studio.setup()
        fixture.lyrics.close()
        const {api,library,router}=listFixture
        const source=fixture.player.tracks[5]
        const tracks=Array.from({length:2000},(_,i)=>({...source,item_id:'k'+(i+1),
          ref:'sc:'+(i===500 ? 50 : i+1),cover_url:null,added_at:100000-i,
          title:([499,500,501].includes(i+1)?'Test ': '')+(i+1)+' · Richtung Norden',
          artist:([501,900].includes(i+1)?'Tail ':'')+'Северный берег',available:true}))
        const a={id:'pl_q',name:'Белые ночи',tracks,track_count:tracks.length,hidden:false,
          duration_ms:600000,owner:null,collaborators:[],covers:[]}
        const other={...a,id:'pl_other',name:'Второй',track_count:7,tracks:[...tracks.slice(0,6),{...tracks[500],item_id:'other'}]}
        const favorites=[...tracks.slice(0,29),{...tracks[500],item_id:'liked'}]
        const clone=x=>JSON.parse(JSON.stringify(x))
        api.favorites=async()=>clone(favorites)
        api.likedRefs=async()=>['sc:50']
        api.playlist=async id=>clone(id===a.id?a:other)
        api.playlists=async()=>[a,other].map(x=>({...x,tracks:null}))
        api.removeDuplicates=async(list,keys)=>{
          if(list!==a.id)throw Error('wrong list')
          const items=a.tracks.filter(x=>keys.includes(x.item_id)).map(({item_id,added_at})=>({item_id,added_at}))
          a.tracks=a.tracks.filter(x=>!keys.includes(x.item_id))
          a.track_count=a.tracks.length
          return {list,items}
        }
        api.restoreDuplicates=async({list,items})=>{
          if(list!==a.id)throw Error('wrong restore')
          const keep=new Set([...a.tracks,...items].map(x=>x.item_id))
          a.tracks=tracks.filter(x=>keep.has(x.item_id))
          a.track_count=a.tracks.length
          return items.length
        }
        window.sourceList=a
        library.liked=new Set(['sc:50'])
        window.calls=[]
        window.sources=[]
        for (const method of ['playList','playShuffled','addToQueue']) {
          fixture.player[method]=(items,pos,ctx)=>{
            calls.push([method,items.map(x=>x.item_id),pos])
            sources.push(method==='playList'?ctx:pos)
          }
        }
        await library.refreshPlaylists()
        router.go('playlist',a.id)
    }""")
    find = page.locator('.shell .find input:visible').first
    rows = page.locator('#tracks .row.list')
    rows.first.wait_for()
    find.fill('Test ')
    page.wait_for_function("document.querySelectorAll('#tracks .row.list').length===3")
    assert page.locator('#tracks .limited').count()==1
    rows.nth(2).press('Enter')
    assert run("calls")==[]
    rows.nth(1).press('Enter')
    assert run("calls")==[['playList',['k499','k500'],1]],run("calls")
    shuffle = page.locator('.shell button.round-btn[aria-label="Перемешать"]:visible').first
    queue = page.locator('.shell button.pill:visible').filter(has_text='В очередь').first
    shuffle.click()
    queue.click()
    assert run("calls.slice(1).map(([m,rows])=>[m,rows])")==[
        ['playShuffled',['k499','k500']],['addToQueue',['k499','k500']]],run("calls")
    find.fill('Tail')
    page.wait_for_function("document.querySelectorAll('#tracks .limited').length===2")
    assert shuffle.is_disabled() and queue.is_disabled()
    listen = page.locator('.shell button.listen:visible').first
    assert listen.is_disabled() and 'За лимитом' in listen.get_attribute('aria-label')
    assert run('sources.slice(0,2)')==['playlist:pl_q','playlist:pl_q']
    for width, height in [(1280,720),(800,650)]:
        page.set_viewport_size({'width':width,'height':height})
        if width==800:
            run("fixture.settings.set('general.language','de')")
        page.wait_for_timeout(250)
        for locked in page.locator('#tracks .limited').all():
            assert locked.evaluate("""el=>{
              const why=el.querySelector('.limit-reason'),del=el.querySelector('.dots')
              return why.scrollWidth<=why.clientWidth+1 && why.getBoundingClientRect().height>0
                && getComputedStyle(del).opacity==='1' && del.getBoundingClientRect().right<=innerWidth
            }""")
        page.screenshot(path=out/f'locked-{width}.png')
    page.set_viewport_size({'width':1280,'height':720})
    run("fixture.settings.set('general.language','ru')")
    find.fill('Test ')
    row = lambda key: page.locator(f'#tracks .row[data-item-id="{key}"]')
    row('k500').wait_for()

    # T07. Удаление с клавиатуры, фокус на открывшейся позиции и одна отмена.
    select = page.get_by_role('button', name='Выбрать треки', exact=True)
    remove = page.locator('.sel button.danger')
    def undo():
        page.locator('.toast button.act').filter(has_text='Отменить').click()
        page.wait_for_function("sourceList.track_count===2000 && document.querySelector('#tracks [data-item-id=k501].limited')")
        assert run("sourceList.tracks.every((x,i)=>x.item_id==='k'+(i+1))")

    select.click()
    row('k500').press('Enter')
    remove.click()
    remove.click()
    page.wait_for_function("document.activeElement?.dataset.itemId==='k501'")
    assert row('k500').count()==0 and page.locator('#tracks .limited').count()==0
    assert '1999' in page.locator('.shell .head .meta:visible').first.inner_text()
    page.screenshot(path=out/'unlocked-500.png')
    undo()

    # T06. Удаление закрытой копии не трогает первую и её лайк.
    select.click()
    row('k501').press('Enter')
    assert page.locator('.sel button[aria-label="Слушать"]').is_disabled()
    remove.click()
    remove.click()
    row('k501').wait_for(state='detached')
    assert run("sourceList.tracks[49].ref==='sc:50' && sourceList.tracks[499].item_id==='k500' && listFixture.library.isLiked('sc:50')")
    undo()
    for keys in [['k1'], ['k15','k499','k780']]:
        run("keys=>listFixture.library.removeFromPlaylist('pl_q',keys)",keys)
        page.wait_for_function("document.querySelector('#tracks [data-item-id=k501]:not(.limited)')")
        assert run("sourceList.tracks[499].item_id")==('k501' if len(keys)==1 else 'k502')
        undo()

    # T15. Меню открыли до смены права. Выделение проверяется в момент запуска.
    run('async()=>{window.testFree=false; await listFixture.library.refreshPlaylists()}')
    page.wait_for_function("document.querySelector('#tracks [data-item-id=k501]:not(.limited)')")
    row('k501').click(button='right')
    track_menu = page.locator('[role=menu] [data-open=playlists]')
    track_menu.wait_for()
    run('async()=>{window.testFree=true; await listFixture.library.refreshPlaylists()}')
    track_menu.wait_for(state='hidden')
    page.wait_for_function("document.querySelector('#tracks [data-item-id=k501].limited')")
    assert run('calls.length')==3
    run('async()=>{window.testFree=false; await listFixture.library.refreshPlaylists()}')
    page.wait_for_function("document.querySelector('#tracks [data-item-id=k501]:not(.limited)')")
    select.click()
    page.locator('.sel button.text').click()
    run('async()=>{window.testFree=true; await listFixture.library.refreshPlaylists()}')
    page.wait_for_function("document.querySelector('#tracks [data-item-id=k501].limited.selected')")
    page.locator('.sel button[aria-label="Слушать"]').click()
    assert run("calls.at(-1)")==['playList',['k499','k500'],0]
    assert run("sources.at(-1)")=='playlist:pl_q'
    page.locator('.sel button.round').click()

    # T11. Локальные файлы за границей видны, но не входят в очередь.
    find.fill('')
    before_offline = len(external)
    run("""()=>{
      const {offline}=listFixture
      offline.refs=new Set([...sourceList.tracks.slice(470,500),...sourceList.tracks.slice(501,513)].map(x=>x.ref))
      offline.on=true
    }""")
    page.wait_for_function("document.querySelectorAll('#tracks .limited').length===12")
    queue.click()
    assert run("calls.at(-1)[1]")==['k'+str(i) for i in range(471,501)]
    assert run('listFixture.offline.refs.size')==42
    assert not external[before_offline:],external[before_offline:]
    run("listFixture.offline.on=false")

    # T05. Та же песня из Любимых и записи № 7 другого списка запускается отдельно.
    for destination, key, context in [('favorites','liked','favorites'), ('pl_other','other','playlist:pl_other')]:
        run("id=>listFixture.router.go('playlist',id)",destination)
        page.wait_for_function("id=>listFixture.router.param===id",arg=destination)
        target = page.locator('#tracks .row.list').filter(has_text='Test 501')
        target.wait_for()
        target.press('Enter')
        assert run("calls.at(-1)[1].at(-1)")==key
        assert run("sources.at(-1)")==context
    assert not errors,errors
    print('SVC-02',run('calls.map(([method,items],i)=>[method,items.length,sources[i]])'))
    browser.close()
