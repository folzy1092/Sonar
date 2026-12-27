"""WIN-A05. Те же измерения, что в установленном клиенте. Только локальные обложки."""
from pathlib import Path
import os
from runpy import run_path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

contrast = run_path(str(Path(__file__).parents[2] / 'scripts' / 'installed-smoke.py'))['cover_contrast']
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=90000)
    page.evaluate("""()=>{
        studio.setup()
        studio.updater.auto=async()=>{}
        const {player:p,settings:s}=fixture
        const cover=color=>{
            const c=document.createElement('canvas')
            c.width=c.height=512
            const g=c.getContext('2d')
            g.fillStyle=color;g.fillRect(0,0,512,512)
            g.font='bold 84px Arial';g.fillStyle='#ffce00';g.fillText('FILES',140,290)
            return c.toDataURL()
        }
        p.tracks=p.tracks.slice(0,2).map((t,i)=>({...t,cover_url:cover(i?'#1466be':'#c54922')}))
        p.order=[0,1]
        s.set('appearance.opacity',80)
        s.set('appearance.tint','full')
        s.set('appearance.cover_strength','strong')
        s.set('appearance.cover_theme',true)
    }""")
    page.locator('button[data-onboard-tip="player"]').first.click()
    for mode in ['dark','light']:
        for glass in [False,True]:
            samples=[]
            for i in [0,1,0]:
                page.evaluate("""async ([mode,glass,i])=>{
                    const {player:p,settings:s}=fixture
                    s.set('appearance.mode',mode)
                    s.set('appearance.glass',glass)
                    p.pos=i
                    await studio.coverInfo(p.current.cover_url)
                    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))
                }""",[mode,glass,i])
                page.wait_for_function("""()=>document.querySelector('.side h1[data-fx-title]')?.textContent===fixture.player.current.title""")
                page.screenshot(path=out/f'{mode}-{glass}-{i}.png')
                sample=contrast(page,mode,glass)
                samples.append(sample)
                print(mode,glass,i,sample)
            assert samples[0]==samples[2] and samples[0]['accent']!=samples[1]['accent'],samples
    assert not errors,errors
    browser.close()
