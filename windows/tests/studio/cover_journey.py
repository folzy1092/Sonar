"""H07. Координаты общей обложки, прерывание и два независимых режима уменьшения движения."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname=='127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='no-preference')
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
          const {player,api,settings,lyrics}=fixture
          settings.set('appearance.animations',true)
          lyrics.view='cover'
          api.favorites=async()=>player.tracks.slice(0,5).map((t,i)=>({...t,item_id:'f'+i}))
          player.playList=(items,pos)=>{player.pos=player.tracks.findIndex(t=>t.ref===items[pos].ref)}
          studio.router.go('playlist','favorites')
          window.frames=[]
          function read(){
            const el=document.querySelector('[data-cover-journey]')
            if (el) {
              const r=el.getBoundingClientRect()
              frames.push([el.dataset.coverJourney,r.x,r.y,r.width])
            }
            requestAnimationFrame(read)
          }
          requestAnimationFrame(read)
        }""")
        row=page.locator('#tracks .row.list').nth(2)
        mini=page.locator('.player-slot button[data-fx-cover]')
        art=page.locator('.fs .col > .art')
        row.locator('.cover img.loaded').wait_for()
        mini.locator('.cover img.loaded').wait_for()
        page.wait_for_timeout(450)
        row.click()
        page.wait_for_timeout(110)
        page.screenshot(path=out/'from-list.png')
        page.wait_for_timeout(450)
        mini.click()
        page.wait_for_timeout(110)
        page.screenshot(path=out/'to-full.png')
        art.locator('.cover img.loaded').wait_for()
        page.wait_for_timeout(450)
        path=run("frames")
        assert len([x for x in path if x[0]=='list'])>1,path
        widths=[x[3] for x in path if x[0]=='open']
        assert len(widths)>1 and max(widths)>min(widths)*1.3,widths
        page.keyboard.press('Escape')
        page.wait_for_timeout(450)
        assert run("frames.some(f=>f[0]==='close')")
        run("frames.length=0;fixture.lyrics.open()")
        page.locator('[data-cover-journey]').wait_for()
        run("document.querySelector('.fs .art').dispatchEvent(new PointerEvent('pointerdown',{bubbles:true,pointerType:'touch',isPrimary:true,pointerId:1}))")
        assert not run("document.querySelector('[data-cover-journey], [data-cover-transit]')!==null")
        page.wait_for_timeout(400)
        for system,enabled in [('reduce',True),('no-preference',False)]:
            page.emulate_media(reduced_motion=system)
            run("on=>fixture.settings.set('appearance.animations',on)",enabled)
            page.wait_for_timeout(100)
            run("frames.length=0;fixture.lyrics.close()")
            page.wait_for_timeout(430)
            row=page.locator('#tracks .row.list').nth(1 if system=='reduce' else 3)
            row.click()
            mini.click()
            art.wait_for()
            page.wait_for_timeout(420)
            assert run("frames.length===0 && !document.querySelector('[data-cover-transit]')")
            assert run("getComputedStyle(document.querySelector('.fs')).transform==='none'")
        assert not errors,errors
        print('H07 · список, мини, полный, закрытие, касание, системный и программный режимы без движения')
    finally:
        print(errors)
        browser.close()
