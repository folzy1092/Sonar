"""L03 и L08. Явные роли, порядок и ширина строк при разных системах письма."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, locale='ru-RU', reduced_motion='reduce')
    page.set_default_timeout(10000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.goto(base + '/tests/lyrics-menu/smoke.html')
    page.wait_for_function("window.fixture?.settings.loaded")
    page.evaluate("""() => {
      const {lyrics:l, player:p} = fixture
      l.view = 'lyrics'
      l.data = {source:'server',isSynced:true,lines:[
        {agent:'v1',text:'Alpha 01'}, {agent:'v2',text:'Beta 02'},
        {text:'Signal 03',isBackground:true}, {text:'04 — اتجاه 123'},
        {text:'語'.repeat(90)}, {text:'W'.repeat(88),words:[
          {text:'W'.repeat(88),time:50,duration:4,isBackground:false,hasSpaceAfter:false}
        ]}
      ].map((line,i)=>({time:i*10,duration:4,isBackground:false,...line}))}
    }""")
    rows = page.locator('.fs .lyrics button[data-line]')
    rows.first.wait_for()
    for width,height in [(1280,720),(1340,1240),(1240,860),(1920,1080),(1024,576)]:
        page.set_viewport_size({'width':width,'height':height})
        page.evaluate('() => new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve(null))))')
        values = rows.evaluate_all("""rows=>rows.map(r=>[r.dataset.line,getComputedStyle(r).textAlign,
          r.scrollWidth-r.clientWidth, r.textContent.slice(0,8)])""")
        assert [v[0] for v in values] == list('012345'),values
        assert [v[1] for v in values[:4]] == ['left','right','right','left'],values
        assert max(v[2] for v in values) < 2, values
        print(width,values[:4])
        if width == 1280:
            page.screenshot(path=str(out/'voices.png'),animations='disabled')
    assert not errors,errors
    browser.close()
