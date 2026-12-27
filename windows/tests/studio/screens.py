"""Реальное приложение для сравнения. Внешние подключения запрещены, окно и данные фиксированы."""
from pathlib import Path
import json, os, sys
from playwright.sync_api import sync_playwright

out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
url = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
data = []
with sync_playwright() as runner:
    browser = runner.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(locale='ru-RU',viewport={'width':1280,'height':720},reduced_motion='reduce')
    page.set_default_timeout(120000)
    page.on('pageerror',lambda e: print('pageerror',str(e)[:200]))
    page.on('response',lambda r: print('response', r.status, r.url[:140]) if r.status >= 400 else None)
    page.route('**/*',lambda r: r.continue_() if r.request.url.startswith((url+'/','data:','blob:')) else r.abort())
    def capture(screen,variant):
        page.evaluate('v=>studio.layout(v)',variant)
        page.evaluate('async()=>{await document.fonts.ready;await Promise.all([...document.images].filter(x=>x.loading!=="lazy").map(x=>x.decode().catch(()=>{})));await new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(done)))}')
        name = f'{screen}-{variant}.png'
        info = page.evaluate('''() => {
          const visible = el => {const r=el.getBoundingClientRect(); return r.width>1 && r.y>=0 && r.bottom<innerHeight-68 && r.x>=0 && r.right<=innerWidth}
          const count = sel=>[...document.querySelectorAll(sel)].filter(visible).length
          return {queue:document.querySelector('.fs .art')?0:count('.pane .row-slot'), covers:count('.page .mix .art'), titles:count('.page .mix .title'), art:count('.fs .art'), overflow:document.documentElement.scrollWidth>innerWidth}
        }''')
        print(name,info,flush=True)
        page.screenshot(path=out/name,animations='disabled')
        data.append([name,info])
    page.goto(url+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate('studio.setup()')
    page.locator('.page .hero').first.wait_for()
    page.wait_for_function('document.querySelectorAll(".page .tile").length > 3')
    for view in ['home','queue','player']:
        if view=='queue':
            page.evaluate('studio.queue()')
            page.locator('.pane .row-slot').first.wait_for()
        if view=='player':
            page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
            page.locator('.fs .art').first.wait_for()
        page.mouse.move(2, 2)
        for style in ['classic','type','color']:
            capture(view,style)
            assert not data[-1][1]['overflow'],data[-1]
            if view == 'home' and style == 'type': assert data[-1][1]['titles'] > 0, data[-1]
    browser.close()
(out/'metrics.json').write_text(json.dumps(data,ensure_ascii=False,indent=2))
