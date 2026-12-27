"""QA-01, QA-03. Состояния настоящей страницы плейлиста в изолированном профиле."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
sizes = [(1280,720),(1340,1240),(1240,900),(1920,1080),(800,650)]
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(reduced_motion='reduce')
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.route('**/*', lambda route: route.continue_() if route.request.url.startswith((base+'/', 'data:', 'blob:')) else route.abort())
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""() => {
        studio.setup()
        fixture.lyrics.close()
        fixture.settings.set('general.language','de')
        const {api,router}=listFixture
        window.sources=[]
        api.servicePlaylist=async id=>{sources.push(id); throw Error('unexpected provider call')}
        api.playlist=async id=>{
            if (id==='pl_wait') return new Promise(resolve=>{ window.finishList=resolve })
            if (id==='pl_failed') throw Error('Verbindung unterbrochen')
            return {id, name:'Lieblingsaufnahmen aus dem vergangenen Sommer '.repeat(6),
              tracks:[],track_count:0,duration_ms:0,covers:[],owner:null,collaborators:[]}
        }
        router.go('playlist','pl_wait')
    }""")

    def measure(state):
        element = page.locator('#tracks .skeleton' if state=='waiting' else '#tracks .empty')
        expect(element).to_be_visible()
        for width,height in sizes:
            page.set_viewport_size({'width':width, 'height':height})
            run("n=>fixture.settings.set('appearance.font_size',n)", 24 if width==800 else 16)
            page.wait_for_timeout(220)
            assert element.evaluate("""el=>{
              const r=el.getBoundingClientRect()
              return r.left>=-1 && r.right<=innerWidth+1 && r.width>0 && r.height>0 &&
                el.scrollWidth<=el.clientWidth+1 && document.documentElement.scrollWidth<=innerWidth
            }"""),(state,width)
            if state!='waiting':
                assert element.evaluate("""el=>{
                    const bounds=el.closest('#tracks').getBoundingClientRect()
                    return [...el.querySelectorAll('h3,p')].every(node=>{
                        const r=node.getBoundingClientRect()
                        return r.top>=bounds.top-1 && r.bottom<=bounds.bottom+1 && r.width>0 && r.height>0
                    })
                }"""),(state,width,'message cropped')
            expect(page.locator('#tracks [data-track-row]')).to_have_count(0)
            expect(page.locator('.shell button.round-btn:visible').first).to_be_disabled()
            if width in (800,1280):
                page.screenshot(path=out/f'{state}-{width}.png',animations='disabled')
        title = element.locator('h3').inner_text() if state!='waiting' else 'loading'
        print(state, title, len(sizes), flush=True)
        return title

    measure('waiting')
    run("listFixture.router.go('playlist','pl_failed')")
    failed = measure('error')
    run("listFixture.router.go('playlist','pl_empty')")
    page.wait_for_function("title=>document.querySelector('#tracks .empty h3')?.textContent!==title",arg=failed)
    empty = measure('empty')
    run("""() => {
        listFixture.offline.on=true
        listFixture.router.go('playlist','sc:playlist:149')
    }""")
    page.wait_for_function("title=>document.querySelector('#tracks .empty h3')?.textContent!==title",arg=empty)
    offline = measure('offline')
    assert len({failed,empty,offline})==3
    assert not run('sources') and not errors,errors
    browser.close()
