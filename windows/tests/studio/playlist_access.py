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
    page.on('pageerror', lambda error: errors.append(str(error)))

    def route(r):
        url = r.request.url
        if not url.startswith((base+'/', 'data:', 'blob:')):
            return r.abort()
        if urlsplit(url).path == '/src/lib/my-subscription.svelte.ts':
            response = r.fetch()
            # Только для синтетического списка. Остальные права не меняются.
            src = response.text()
            marker = 'export const myQuotasOn = () => '
            assert marker in src
            return r.fulfill(response=response, body=src.replace(marker, marker+'true || '))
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
          title:([499,500,501].includes(i+1)?'Test ': '')+(i+1)+' · Richtung Norden',
          artist:([501,900].includes(i+1)?'Tail ':'')+'Северный берег',available:true}))
        const a={id:'pl_q',name:'Белые ночи',tracks,track_count:tracks.length,hidden:false,
          duration_ms:600000,owner:null,collaborators:[],covers:[]}
        api.playlist=async()=>JSON.parse(JSON.stringify(a))
        api.playlists=async()=>[{...a,tracks:null}]
        api.removeFromPlaylist=async(id,keys)=>{a.tracks=a.tracks.filter(x=>!keys.includes(x.item_id))}
        window.calls=[]
        for (const method of ['playList','playShuffled','addToQueue']) {
          fixture.player[method]=(items,pos)=>calls.push([method,items.map(x=>x.item_id),pos])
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
    run("async()=>{await listFixture.library.removeFromPlaylist('pl_q',['k500'])}")
    page.wait_for_function("document.querySelectorAll('#tracks .limited').length===1")
    assert rows.count()==2 and '501' in rows.first.inner_text()
    rows.nth(1).press('Enter')
    assert run('calls.length')==3
    rows.first.press('Enter')
    assert run("calls[3]")==['playList',['k501'],0],run("calls")
    assert not errors,errors
    print('SVC-02',run('calls'))
    browser.close()
