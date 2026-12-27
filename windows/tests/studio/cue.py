"""I02. Полный плеер с обычной очередью и с подтверждённым планом, замена и отмена."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(45000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e: (errors.append(str(e)),print('pageerror',e)))
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    run = page.evaluate
    run("studio.setup()")
    page.locator('.player-slot').get_by_role('button', name='Полноэкранный плеер').click()
    fs = page.locator('.fs')
    fs.locator('.art img.loaded').wait_for()
    line = fs.locator('.upcoming:visible')
    line.wait_for()
    assert 'Далее' in line.inner_text()
    page.screenshot(path=out/'plain.png',animations='disabled')
    run("""() => {
        const p=fixture.player
        window.cue=(outMs=285000,to=1,phase='planned')=>{
            p.blend.next={from:p.tracks[0],to:p.tracks[to],plan:{outMs}}
            p.blend.phase=phase
        }
        cue()
    }""")
    page.wait_for_function("document.querySelector('.upcoming')?.textContent.includes('4:45')")
    page.screenshot(path=out/'planned.png',animations='disabled')
    for command, want in [('cue(275000)', '4:35'), ('cue(270000,1,"prerolling")', '4:30'),
                          ('cue(285000,2)', 'Далее'), ('cue(1)', 'Далее'),
                          ('cue(285000,1,"fallback")', 'Далее'), ('cue()', '4:45'),
                          ('fixture.player.blend.next=null', 'Далее')]:
        run(command)
        assert want in line.inner_text(), (command,line.inner_text())
        if want=='Далее': assert 'Blend' not in line.inner_text()
    run("fixture.player.order=[0,2,1]")
    assert run("fixture.player.tracks[2].title") in line.inner_text()
    run("fixture.player.order=[0]")
    line.wait_for(state='hidden')
    run("fixture.player.order=[0,1,2];cue()")
    for index,(w,h) in enumerate([(1280,720),(1340,1240),(1240,800),(1920,1080),(800,650),(360,740)]):
        page.set_viewport_size({'width':w,'height':h})
        run("""([i,lang]) => {
          const {settings,player}=fixture
          settings.set('general.language',lang)
          player.tracks[1].title=player.tracks[36].title
          document.querySelector('.fs').style.setProperty('--fs',i===4?'1.5':'1')
        }""",[index,['ru','en','uk','es','de','pl'][index]])
        page.wait_for_timeout(180)
        box=line.bounding_box()
        assert box and box['x']>=-1 and box['x']+box['width']<=w+1 and box['y']+box['height']<=h,box
        transport = fs.locator('footer .transport').bounding_box()
        assert box['y'] + box['height'] <= transport['y'], (box,transport)
        assert '4:45' in line.inner_text()
        assert line.evaluate('e=>e.scrollWidth<=e.clientWidth+1')
        if index in (4,5): page.screenshot(path=out/f'cue-{w}.png',animations='disabled')
    assert not errors,errors
    print('I02 OK')
    browser.close()
