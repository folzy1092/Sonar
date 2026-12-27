"""N06. Настоящие страницы Sonar, локальные профили и граница записи без IPC."""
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
    page.set_default_timeout(12000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e: (errors.append(str(e)),print('pageerror',e)))
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""async () => {
      studio.setup()
      // Synthetic update notices belong to their own fixture, not the comparison target.
      studio.updater.popup=false;studio.updater.check=async()=>{}
      const {api,library,router,invalidateImportScope,playlistMenu,offline}=listFixture
      const {player:p,settings:s}=fixture
      const row=(i,id) => ({...p.tracks[i],ref:'sc:'+i,item_id:'item'+id,added_at:id,available:true})
      const list=(id,name,indices) => ({id,name,tracks:indices.map(row),track_count:indices.length,
        duration_ms:600000,hidden:false,owner:null,collaborators:[],covers:[]})
      const a=list('pl_a','На работу',[0,1,0,2,3])
      const b=list('pl_b','В дорогу',[3,0,4,5,4])
      const c=list('pl_c','Архив',Array.from({length:131},(_,i)=>i%30))
      b.tracks[3]={...b.tracks[3],title:a.tracks[0].title,artist:a.tracks[0].artist,ref:'sp:5',available:false}
      const test=window.compareTest={api,library,router,playlistMenu,offline,a,b,c,saved:[],scope:'A',invalidateImportScope}
      s.verifiedProfileStamp=()=>test.scope
      api.favorites=async()=>[]
      api.playlists=async()=>{
        if(test.failRead){test.failRead=false;throw Error('fixture reread')}
        return [a,b,c,...test.saved].map(p=>({...p,tracks:null}))
      }
      api.playlist=async id=>{
        if(test.block===id) await new Promise(res=>test.resume=res)
        if(test.error===id) throw new Error('Ошибка чтения')
        return JSON.parse(JSON.stringify([a,b,c,...test.saved].find(p=>p.id===id)))
      }
      api.createPlaylist=async(name,tracks,stamp)=>{
        if(stamp!==test.scope) throw new Error('Чужой профиль')
        if(test.reject) throw new Error('Ошибка записи')
        if(test.slow) await new Promise(res=>test.finish=res)
        const created={...list('pl_new',name,[]),tracks,track_count:tracks.length}
        test.saved.push(created)
        return created
      }
      await library.refreshPlaylists()
      router.go('playlist',a.id)
    }""")
    modal = page.get_by_role('dialog', name='Сравнить плейлисты')
    open_button = page.get_by_role('button', name='Сравнить плейлисты', exact=True)
    create = modal.get_by_role('button',name='Создать плейлист', exact=True)
    def item(text):
        return modal.get_by_role('button',name=text,exact=True)
    def shot(name):
        page.screenshot(path=out/(name+'.png'),animations='disabled')
    def select(name):
        modal.locator('[aria-haspopup="listbox"]').click()
        modal.get_by_role('option',name=name).click()
    def refs():
        return run("compareTest.saved.map(p=>p.tracks.map(t=>t.ref))")

    before = run('JSON.stringify([compareTest.a, compareTest.b])')
    open_button.click()
    item('Общие треки · 2').wait_for()
    shot('common')
    item('Только во втором · 2').click()
    modal.get_by_text('Этот трек недоступен',exact=False).wait_for()
    item('Оба целиком · 6').click()
    modal.get_by_role('switch').click()
    item('Оба целиком · 10').wait_for()
    modal.get_by_role('textbox').fill('Новый маршрут')
    run('compareTest.reject=true')
    create.click()
    modal.locator('[role=status]').wait_for()
    assert refs()==[]
    run('compareTest.reject=false; compareTest.slow=true')
    create.click()
    page.wait_for_function('Boolean(compareTest.finish)')
    assert create.is_disabled()
    run('compareTest.failRead=true; compareTest.finish(); compareTest.slow=false')
    modal.wait_for(state='hidden')
    assert refs()==[['sc:0','sc:1','sc:0','sc:2','sc:3','sc:3','sc:0','sc:4','sp:5','sc:4']]
    assert run('compareTest.saved[0].name') == 'Новый маршрут'
    assert run('compareTest.library.playlists.some(p=>p.id===compareTest.saved[0].id)')
    assert run('JSON.stringify([compareTest.a, compareTest.b])')==before

    open_button.click()
    # The acknowledged new playlist is now in the selector; reopen with the original pair.
    select('В дорогу')
    item('Общие треки · 2').wait_for()
    run('compareTest.a.tracks.shift()')
    create.click()
    modal.get_by_text('Состав изменился.',exact=False).wait_for()
    assert len(refs())==1
    run("compareTest.block='pl_c'")
    select('Архив')
    page.wait_for_function('Boolean(compareTest.resume)')
    select('Любимые')
    run('compareTest.resume(); compareTest.block=null')
    item('Общие треки · 0').wait_for()
    assert create.is_disabled()
    select('Архив')
    modal.get_by_role('switch').click()
    item('Только во втором · 111').click()
    item('Дальше').click()
    modal.get_by_text('51–100 из 111').wait_for()
    page.keyboard.press('Escape')
    modal.wait_for(state='hidden')

    run("compareTest.error='pl_b'; compareTest.playlistMenu.openOwn(compareTest.a,180,140)")
    page.get_by_role('menuitem',name='Сравнить плейлисты',exact=True).click()
    select('В дорогу')
    modal.get_by_role('alert').wait_for()
    run('compareTest.error=null')
    item('Повторить').click()
    item('Общие треки · 2').wait_for()
    run("compareTest.resume=null; compareTest.block='pl_b'")
    create.click()
    page.wait_for_function('Boolean(compareTest.resume)')
    run("""() => {
      const t=compareTest
      t.scope='B'; t.invalidateImportScope(); t.scope='A'; t.invalidateImportScope()
      t.block=null; t.resume()
    }""")
    modal.wait_for(state='hidden')
    assert len(refs())==1

    run('compareTest.offline.on=true; compareTest.library.playlists=[compareTest.a]')
    open_button.click()
    item('Общие треки · 0').wait_for()
    assert modal.locator('[aria-haspopup="listbox"]').count()==0
    item('Только в первом · 4').click()
    create.click()
    modal.wait_for(state='hidden')
    assert refs()[1]==['sc:1','sc:0','sc:2','sc:3']
    run('compareTest.offline.on=false')

    for width,height,language,scale in [(1340,1240,'uk',1),(1240,720,'pl',1),(1920,1080,'es',1),(470,650,'de',1.5),(1280,720,'en',1)]:
        page.set_viewport_size({'width':width,'height':height})
        run("""([lang,scale]) => {
          fixture.settings.set('general.language',lang)
          fixture.settings.set('appearance.surface',lang==='de'?'monolith':'classic')
          fixture.settings.set('appearance.font_size',16*scale)
          compareTest.a.name='Заголовок'.repeat(14)
        }""",[language,scale])
        page.locator('.bar .tool:has(.i-stack)').first.click()
        dialog=page.locator('dialog[open]')
        dialog.locator('li').first.wait_for()
        assert dialog.evaluate('(el)=>[el,...el.querySelectorAll(".body,button,.seg,form")].every(x=>x.scrollWidth<=x.clientWidth+2)'),language
        shot(language)
        page.keyboard.press('Escape')
        dialog.wait_for(state='hidden')
    assert not errors, errors
    browser.close()
    print('N06 OK')
