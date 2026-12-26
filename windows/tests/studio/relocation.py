"""M07. Две копии одного файла, отказ и повторный выбор через настройки."""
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
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base + '/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    page.evaluate("""() => {
      studio.setup()
      const {api,settingsPanel}=listFixture
      fixture.settings.set('storage.music_folders',['Demo'])
      window.links=[]
      api.storageUsage=async()=>({tracks_bytes:0,covers_bytes:0,lyrics_bytes:0,downloaded_bytes:0,db_bytes:1024,
        recent_bytes:0,downloaded:0,track_prefs:0,blend:0,blend_bytes:0})
      api.searchHistoryCount=async()=>0
      api.localTracks=async()=>[]
      api.localChoices=async()=>links.length>1?[]:[{old:'local:a', title:'Local song',candidates:[
        ['local:1','Demo/one/song.wav'], ['local:2','Demo/two/song.wav']]}]
      api.localChoose=async(old,target)=> {
        links.push([old,target])
        if(links.length===1)throw new Error('changed')
      }
      settingsPanel.show('system','storage')
    }""")
    one=page.get_by_role('button',name='Demo/one/song.wav')
    two=page.get_by_role('button',name='Demo/two/song.wav')
    two.wait_for(timeout=20000)
    two.scroll_into_view_if_needed()
    assert page.evaluate('links.length') == 0
    two.click()
    one.wait_for()
    one.focus()
    page.screenshot(path=out/'relink.png',animations='disabled')
    page.keyboard.press('Enter')
    two.wait_for(state='detached',timeout=6000)
    assert page.evaluate('links') == [['local:a','local:2'],['local:a','local:1']]
    page.evaluate("""() => {
      window.savedFolders=[]
      listFixture.api.setSetting=async (k,v)=>{ if(k==='storage.music_folders') savedFolders.push(v) }
      listFixture.api.localRescan=async()=>({total:0,added:0,removed:1,updated:0,missing:0})
    }""")
    remove=page.get_by_role('button',name='Убрать папку',exact=True).first
    remove.click()
    dialog=page.get_by_role('alertdialog')
    assert 'Demo' in dialog.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='detached')
    assert page.evaluate('savedFolders') == []
    remove.click()
    dialog.get_by_role('button',name='Убрать папку').click()
    page.wait_for_function('savedFolders.length > 0')
    assert page.evaluate('savedFolders') == [[]]
    remove.wait_for(state='detached')
    assert not errors,errors
    browser.close()
    print('M07 O08 OK')
