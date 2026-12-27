"""H03, H06. Смена плотности в середине длинного плейлиста с повторами."""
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
    run = page.evaluate
    run("""async () => {
      studio.setup()
      const {api,library,router}=listFixture
      const tracks=Array.from({length:800},(_,i)=>({...fixture.player.tracks[i%10],item_id:'item'+i,
        artist:'Медленные птицы • ' + (i+1), duration_ms:6666000, available:true}))
      const a={id:'pl_a',name:'По дороге домой',tracks,track_count:tracks.length,hidden:false,
        duration_ms:600000,owner:null,collaborators:[],covers:[]}
      api.playlist=async()=>JSON.parse(JSON.stringify(a))
      api.playlists=async()=>[{...a,tracks:null}]
      await library.refreshPlaylists()
      router.go('playlist',a.id)
    }""")
    page.locator('#tracks .row.list').nth(42).wait_for(state='attached')
    settle = """() => new Promise(done => requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(null)))))"""
    def anchor():
        run(settle)
        return run("""() => {
           const host=document.querySelector('#tracks'), rows=[...host.querySelectorAll('.row.list')]
           const top=host.getBoundingClientRect().top
           const first=rows.find(r=>r.getBoundingClientRect().bottom>top)
           const box=first.getBoundingClientRect()
           return [rows.indexOf(first), Math.round(box.top-top), Math.round(box.height)]
        }""")
    def shot(name):
        page.screenshot(path=out/(name+'.png'),animations='disabled')
    def same(before,after):
        assert after[0]==before[0] and abs(after[1]-before[1])<=2,(before,after)
    run("""() => {
      const host=document.querySelector('#tracks'), row=host.querySelectorAll('.row.list')[42]
      host.scrollTop+=row.getBoundingClientRect().top-host.getBoundingClientRect().top+6
    }""")
    start=anchor()
    shot('normal')
    run("listFixture.settingsPanel.show('interface','look')")
    page.get_by_text('Плотность списка',exact=True).first.wait_for()
    page.get_by_role('button',name='Компактно',exact=True).first.click()
    shot('choice')
    run('listFixture.settingsPanel.close()')
    compact=anchor()
    shot('compact')
    print('normal, compact',start,compact)
    same(start,compact)
    assert compact[2] < start[2]
    run("fixture.settings.set('appearance.library_density','spacious')")
    spacious=anchor()
    shot('spacious')
    same(start,spacious)
    assert spacious[2]>start[2]
    for width,height,size in [(1340,1240,16),(1240,720,20),(1920,1080,32),(1280,720,32),(680,780,20)]:
        page.set_viewport_size({'width':width,'height':height})
        run("""size=>{
          fixture.settings.set('appearance.surface','monolith')
          fixture.settings.set('general.language','de')
          fixture.settings.set('appearance.font_size',size)
          fixture.settings.set('appearance.library_density','normal')
        }""",size)
        anchor()
        shot('de-'+str(width))
        assert run("""() => {
          const host=document.querySelector('#tracks'), v=host.getBoundingClientRect()
          const shown=[...host.querySelectorAll('.row.list')].filter(el=>{
             const r=el.getBoundingClientRect(); return r.top>=v.top && r.bottom<=v.bottom
          })
          return shown.length>0 && shown.every(el=>{
            const dur=el.querySelector('.dur'), dots=el.querySelector('.dots')
            return dur.scrollWidth<=dur.clientWidth+1 &&
              dur.getBoundingClientRect().right<=dots.getBoundingClientRect().left+1 &&
              dots.getBoundingClientRect().right<=v.right+1
          })
        }"""),(width,height,size)
    assert not errors,errors
    browser.close()
    print('H03/H06 OK')
