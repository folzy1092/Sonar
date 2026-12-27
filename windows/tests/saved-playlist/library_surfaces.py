"""Role 4 neighboring surfaces, no network/music/files outside synthetic providers."""
import os
from playwright.sync_api import sync_playwright,expect
base=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5345')
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(locale='ru',viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=90000)
    run=page.evaluate
    run("""async()=>{
      studio.setup();studio.updater.popup=false;studio.updater.check=async()=>{}
      const {api,library,router,downloads}=listFixture
      const row={...fixture.player.tracks[0],ref:'sc:705',title:'Fixture download'}
      const file={...row,ref:'local:701',title:'Fixture file'}
      const own=(id,name,hidden)=>({id,name,revision:'1',updated_at:1,created_at:1,source_ref:null,owner:null,hidden,collaborators:[],track_count:1,duration_ms:1000,covers:[],tracks:null})
      const lists=[own('pl_visible','Fixture visible',false),own('pl_hidden','Fixture hidden',true)]
      fixture.settings.verifiedProfileStamp=()=>'fixture'
      window.creation={calls:0,waiting:false,failReads:false}
      api.createPlaylist=async(name,tracks,stamp)=>{
        if(stamp!=='fixture')throw Error('wrong scope')
        creation.calls++;creation.waiting=true;await new Promise(r=>creation.release=r)
        const newList=own('pl_new',name,false);lists.push(newList);creation.failReads=true
        return structuredClone(newList)
      }
      api.playlists=async()=>{if(creation.failReads)throw Error('read fail');return structuredClone(lists)}
      api.playlist=async id=>({...lists.find(p=>p.id===id),tracks:[{...row,item_id:'occ-sc'}]})
      api.likedRefs=async()=>[]
      api.localTracks=async()=>[file]
      api.offlineTracks=async()=>[row]
      downloads.refs=new Set([row.ref])
      await library.load(true)
      router.go('library')
    }""")
    def tab(name):
        t=page.get_by_role('tab',name=name,exact=True)
        t.click();expect(t).to_have_attribute('aria-selected','true')
    def item(name):
        return page.locator('.block').get_by_text(name,exact=True).first
    tab('Все');expect(item('Fixture visible')).to_be_visible();expect(item('Fixture hidden')).to_have_count(0)
    tab('Плейлисты');expect(item('Fixture hidden')).to_be_visible()
    for name in ['Альбомы','Исполнители']:
        tab(name);expect(item('Fixture hidden')).to_have_count(0)
    tab('Все');item('Файлы').click()
    expect(page.locator('#tracks')).to_contain_text('Fixture file')
    run('listFixture.router.back()')
    item('Скачанное').click();expect(page.locator('#tracks')).to_contain_text('Fixture download')
    run('listFixture.router.back()')
    page.get_by_role('button',name='Создать плейлист',exact=True).click()
    form=page.locator('form.create')
    form.get_by_role('textbox').fill('Fixture created')
    form.evaluate('(f)=>{f.requestSubmit();f.requestSubmit()}')
    page.wait_for_function('creation.waiting')
    expect(form.get_by_role('button',name='Создать',exact=True)).to_be_disabled()
    assert run('creation.calls')==1
    run('creation.release()')
    page.wait_for_function("listFixture.router.param==='pl_new'")
    assert run("listFixture.library.playlists.some(p=>p.id==='pl_new'&&p.name==='Fixture created')")
    print('PASS one direct create, checked stamp and receipt after failed reread.')
    print('PASS 4/4 library tabs, hidden list, local file and download rows; no actual disk/provider IO.')
    browser.close()
