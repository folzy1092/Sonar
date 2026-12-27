"""Переключение в настройках и три настоящих экрана. Стенды исключают IPC и внешний трафик."""
import os, sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
    page.set_default_timeout(120000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e:errors.append(str(e)))
    page.goto(base+'/tests/settings-preview/fixture.html',wait_until='commit')
    switch = page.locator('#look').get_by_role('switch',name='Крупный шрифт и плотная сетка')
    switch.wait_for()
    assert switch.get_attribute('aria-checked')=='false'
    before = page.evaluate("Object.fromEntries(['appearance.surface','appearance.font_size','tabs.style','mini.style','appearance.icon_stroke'].map(k=>[k,fixture.settings.get(k)]))")
    for value in [True,False]:
        switch.press('Space')
        page.wait_for_function("v=>document.documentElement.hasAttribute('data-studio-layout')===v",arg=value)
        assert page.evaluate("o=>Object.entries(o).every(([k,v])=>fixture.settings.get(k)===v)",before)
        assert switch.get_attribute('aria-checked') == str(value).lower()
    print('Клавиатура, включение и отключение без изменения других настроек',flush=True)
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate("studio.setup();fixture.settings.set('appearance.studio_layout',true)")
    page.wait_for_function("document.documentElement.hasAttribute('data-studio-layout') && document.querySelector('.page .hero')")
    def check(scene,width,height,scale):
        page.set_viewport_size({'width':width,'height':height})
        page.evaluate("v=>fixture.settings.set('appearance.font_size',v)",scale)
        page.evaluate("async()=>{await document.fonts.ready;await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))}")
        info=page.evaluate("""()=>{
          const rect = s=>document.querySelector(s)?.getBoundingClientRect()
          const art=rect('.fs .art'), seek=rect('.fs .seek'), footer=rect('.fs footer'), q=rect('.pane .row.queue')
          const title=rect('.fs .cover-credits h1')
          const mini=rect('.player-slot .mini'), artist=rect('.player-slot .mini .artist')
          return {artist: !mini || !artist || (artist.top >= mini.top && artist.bottom <= Math.min(innerHeight, mini.bottom)+1),
            miniHeight:mini?.height,overflow:document.documentElement.scrollWidth>innerWidth,
            actions:footer && [...document.querySelectorAll('.fs footer button')].every(button=>{
              const r=button.getBoundingClientRect()
              return r.left>=-1 && r.right<=innerWidth+1
            }), width:rect('.pane .row.queue .meta')?.width, row:q?.height, square:art && Math.abs(art.width-art.height)<1,
            timeline:seek && seek.bottom<=footer.top+1 && seek.left>=0 && seek.right<=innerWidth+1,
            title:title && title.top>=0 && title.bottom<innerHeight && title.right<=innerWidth+1,
            artTop:art?.top, controls:footer?.top, seek:seek?.bottom}
        }""")
        print(scene,width,height,scale,info,flush=True)
        if scene=='home' and (not info['artist'] or (scale==16 and info.get('miniHeight')!=64)):
            errors.append(['mini',width,scale,info])
        if info['overflow'] or (scene=='player' and not all(info.get(k) for k in ('timeline','title','square','actions'))) or (scene=='queue' and ((info.get('row') or 0)<44 or (info.get('width') or 0)<scale*5)):
            errors.append([scene,width,scale,info])
        if width==1280 or (scale==32 and width==800):
            page.screenshot(path=out/f'{scene}-{width}-{scale}.png',animations='disabled')
    page.mouse.move(4,4)
    for screen in ['home','queue','player']:
        if screen=='queue':
            page.evaluate('studio.queue()')
            page.locator('.pane .row.queue').first.wait_for()
        if screen=='player':
            page.set_viewport_size({'width':1280,'height':720})
            page.evaluate("fixture.settings.set('appearance.font_size',16)")
            page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
            page.locator('.fs .art').first.wait_for()
            page.mouse.move(3,3)
        for width,height,scale in [(1280,720,16),(1340,1240,16),(1240,900,20),(1920,1080,16),(800,650,32)]:
            check(screen,width,height,scale)
        if screen=='home':
            for w,h in [(1280,720),(1340,1240),(1240,900),(1920,1080)]:
                check(screen,w,h,32)
    page.evaluate("fixture.lyrics.close()")
    page.wait_for_selector('.fs',state='hidden')
    page.reload(wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate("fixture.settings.set('appearance.studio_layout',true);studio.setup(true,true);fixture.settings.set('appearance.surface','monolith');fixture.settings.set('appearance.font_display','Unbounded Variable')")
    check('long-de',1280,720,16)
    page.evaluate("studio.empty()")
    check('empty-de',1280,720,16)
    browser.close()
    assert not errors,errors
