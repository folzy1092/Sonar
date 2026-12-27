"""K02. Реальная Главная и кнопка продолжения, синтетический список, без звука."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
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
    run("""() => {
      studio.setup()
      const {api,playlistRows,router}=listFixture,p=fixture.player
      const a={...p.tracks[1],item_id:'first',duration_ms:180000,available:true}
      const rows=[a,{...a,ref:'sc:999',item_id:'other'},{...a,item_id:'second'}]
      window.live={id:'pl_demo',name:'Для дороги',tracks:rows,owner:null,collaborators:[],hidden:false}
      api.playlist=async()=>JSON.parse(JSON.stringify(live))
      p.tracks=playlistRows(rows,'pl_demo')
      p.context='playlist:pl_demo'
      p.contextTitle='Старое название'
      p.durationMs=180000
      p.order=[2,0,1]
      p.entryIds=[4,5,6]
      p.pos=0
      p.positionMs=42000
      window.calls=[]
      p.play=async()=>calls.push([p.entryIds[p.order[p.pos]],p.positionMs,p.context,p.order.join(',')])
      router.go('home')
    }""")
    card=page.locator('[data-local-menu="continue"]')
    button=card.locator('button')
    button.wait_for()
    assert 'Для дороги' in card.inner_text() and 'Трек 3' in card.inner_text()
    page.screenshot(path=out/'continue.png')
    button.focus()
    page.keyboard.press('Enter')
    page.wait_for_function("calls.length===1")
    assert run("calls[0]")==[6,42000,'playlist:pl_demo','2,0,1']
    run('live.tracks.pop()')
    button.click()
    card.wait_for(state='detached')
    assert run('calls.length')==1
    run("""() => {
      const p=fixture.player
      p.context='album:scalb:1'
      p.contextTitle='На закате'
      p.tracks=p.tracks.map((r,i)=>listFixture.albumRow({...r},p.context,i+8))
    }""")
    button.wait_for()
    assert 'Трек 10' in card.inner_text()
    run("fixture.player.tracks[2].available=false")
    card.wait_for(state='detached')
    run("fixture.player.tracks[2].available=true")
    button.wait_for()
    run('listFixture.privateSession.set(true)')
    card.wait_for(state='detached')
    run('listFixture.privateSession.set(false)')
    run('() => new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(null))))')
    assert not card.count() and run("calls.length") == 1 and not errors, errors
    browser.close()
    print("K02 PASS restored slot, position, order, stale list, album, unavailable and private")
