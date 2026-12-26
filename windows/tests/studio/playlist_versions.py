"""P05, N07. Настоящие страницы Sonar, локальные профили и граница записи без IPC."""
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
    page.on('pageerror',lambda e: (errors.append(str(e)),print('pageerror',e.stack)))
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""async () => {
      studio.setup()
      const {api,invalidateImportScope,playlistMenu}=listFixture
      const a={id:'pl_a',name:'На работу',track_count:3,hidden:false,owner:null,collaborators:[],covers:[]}
      const test=window.compareTest={saved:[],scope:'A',invalidateImportScope}
      fixture.settings.verifiedProfileStamp=()=>test.scope
      api.playlists=async()=>[a]
      api.playlistVersions=async(id,capture,scope)=>{
        if (scope!==test.scope || id!==a.id) throw Error('scope')
        if (capture) test.saved.push({kind:'manual',id:'v1',at:1,name:'Список 1',count:123})
        return [...test.saved]
      }
      api.reviewVersion=async()=>({name:'Список 2',target:'Список 1',stamp:'ok',rows:[
        {id:'1',title:'Повтор',track:'sc:1',before:0,after:1},
        {id:'2',title:'Повтор',track:'sc:1',before:1,after:null},
        ...Array.from({length:122},(_,i)=>({id:'id'+i,title:'Трек '+i,track:'sc:'+i,before:null,after:i+2}))]})
      api.restoreVersion=async(id,key,stamp,scope)=>{
        if (id!==a.id||key!=='v1'||stamp!=='ok'||scope!==test.scope) throw Error('scope')
        if (test.stale) throw 'version_changed'
        test.applied=true
      }
      playlistMenu.openOwn(a,180,140)
    }""")
    page.get_by_role('menuitem',name='Версии плейлиста').click()
    dialog=page.get_by_role('dialog')
    button=lambda name:dialog.get_by_role('button',name=name,exact=True)
    button('Сохранить версию').click()
    button('Сохранённая версия').click()
    dialog.get_by_text('Перемещено',exact=False).first.wait_for()
    assert dialog.get_by_text('Повтор',exact=True).count()==2
    button('Показать ещё').click()
    button('Показать ещё').click()
    dialog.get_by_text('Трек 121',exact=True).wait_for()
    page.screenshot(path=out/'versions.png')
    page.set_viewport_size({'width':390,'height':720})
    assert dialog.evaluate('(d)=>d.scrollWidth<=d.clientWidth+1')
    button('Восстановить версию').click()
    assert not run('!!compareTest.applied')
    button('Назад').click()
    run('compareTest.stale=true')
    for _ in range(2): button('Восстановить версию').click()
    dialog.get_by_text('Состав изменился. Сравни версии ещё раз.').wait_for()
    assert not run('!!compareTest.applied')
    run('compareTest.stale=false')
    button('Сохранённая версия').click()
    for _ in range(2): button('Восстановить версию').click()
    page.wait_for_function('compareTest.applied')
    run("compareTest.scope='B'; compareTest.invalidateImportScope()")
    dialog.wait_for(state='hidden')
    assert not errors,errors
    browser.close()
    print('P05 N07 OK')
