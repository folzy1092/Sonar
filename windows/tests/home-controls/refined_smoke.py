"""Run against Vite: real Home entry, queue and handoff controls; no live account needed."""
import os
from datetime import datetime
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
TITLE = {
    'ru': 'Продолжить с {}', 'en': 'Continue from {}', 'uk': 'Продовжити з {}',
    'es': 'Continuar desde {}', 'de': 'Von {} fortsetzen', 'pl': 'Kontynuuj z {}',
}

def pins_geometry(p):
    return p.locator('.pins .pin').evaluate_all('es => es.map(e => {const r=e.getBoundingClientRect();return [r.x,r.y,r.width,r.height]})')

def pins_in_shelf(p):
    grid_y = p.locator('.pins ul').bounding_box()['y']
    return [(x,y-grid_y,w,h) for x,y,w,h in pins_geometry(p)]

def no_overflow(p):
    for selector in ('main.card > .scroll', '.pins', '.handoff .resume-main', '.handoff .text b'):
        assert p.locator(selector).evaluate('e=>e.scrollWidth<=e.clientWidth+1'), selector

def settled(p):
    p.evaluate('document.fonts.ready')
    p.wait_for_function('[document.querySelector("main.card > .scroll"), ...document.querySelectorAll(".pins li")].every(e=>e.getAnimations().every(a=>a.playState==="finished"))')

def tooltip(locator):
    # App moves native title hints into its shared tooltip layer.
    return locator.evaluate('e=>e.dataset.tip??e.title')

def geometry(p, n):
    settled(p)
    resume = p.locator('.handoff .resume').bounding_box()
    grid = p.locator('.pins ul').bounding_box()
    gap = p.locator('.pins ul').evaluate('e=>parseFloat(getComputedStyle(e).columnGap)')
    width = min(grid['width'], 232)
    cols = min(4, int((grid['width']+gap+0.01)//(width+gap)))
    shelf = p.locator('.pins').bounding_box()
    assert resume['width'] >= width-1, (grid, resume)
    assert resume['x']+resume['width'] <= shelf['x']+shelf['width']+1, (shelf,resume)
    assert abs(resume['x'] - (grid['x'] + (n % cols)*(width+gap))) <= 1, (n, cols, grid, resume)
    if n:
        x, y, w, h = pins_geometry(p)[-1]
        if n % cols:
            assert abs(resume['y']-y) <= 1, (n, cols, resume, y)
            assert abs(resume['x']-x-w-gap) <= 1, (n, cols, resume, x, w)
        else:
            assert resume['y'] >= y+h+gap-1, (n, cols, resume, y, h)
    if p.locator('.pane-slot .pane').count():
        pane=p.locator('.pane-slot .pane').bounding_box()
        assert resume['x']+resume['width'] < pane['x'], (pane,resume)
    no_overflow(p)
    return resume, cols

def open_home(browser, width=1500):
    page = browser.new_page(viewport={'width':width,'height':920},locale='ru-RU',timezone_id='UTC',reduced_motion='reduce')
    page.clock.set_fixed_time(datetime.fromisoformat('2026-12-20T14:00:00+00:00'))
    page.goto(base+'/tests/home-controls/fixture.html',wait_until='commit',timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    page.evaluate("seedHome().then(()=>{sampleHome();mockResume()})")
    return page

def queue_button(page):
    return page.locator('.player-slot').get_by_role('button',name='Очередь',exact=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),ignore_default_args=['--disable-dev-shm-usage'],args=['--disable-gpu','--disable-webgl','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page = open_home(browser)
    resume = page.get_by_role('button',name='Продолжить с iPhone',exact=True)
    expect(resume).to_be_visible()
    title=page.locator('.hero h1')
    expect(title).to_have_text('Добрый день, folzy')
    expect(title.locator('em')).to_have_text('folzy')
    assert title.locator('em').evaluate("""e => {
       const r = e.getBoundingClientRect(), heading = e.closest('h1').getBoundingClientRect();
       return r.top >= heading.top + 20 && Math.abs(r.x-heading.x) < 1;
    }""")
    assert page.locator('.hero .mix-entry').bounding_box()['y']-title.bounding_box()['y']-title.bounding_box()['height'] >= 20
    queue=queue_button(page)

    # A short offer is compact. A realistic title/artist/queue line gains width
    # from the same start, without stealing a place from a pin or the queue.
    detail=resume.locator('small')
    long_line='Silver Lines · North Avenue · 20 треков в очереди'
    headless_text_clipped='e=>e.scrollWidth>e.clientWidth+1'
    for theme in ('dark','light'):
        page.set_viewport_size({'width':1297,'height':920})
        page.evaluate('theme=>{testTheme(theme);testPins(3);testOffer()}',theme)
        short, _=geometry(page,3)
        assert abs(short['width']-232) <= 1, short
        old=pins_in_shelf(page)
        page.evaluate("testOffer({title:'Silver Lines',artist:'North Avenue',queueCount:20})")
        expect(resume).to_have_accessible_description(long_line)
        assert tooltip(detail)==long_line
        roomy, _=geometry(page,3)
        assert abs(roomy['x']-short['x'])<=1 and roomy['width']>short['width']+20, (short,roomy)
        assert not detail.evaluate(headless_text_clipped)
        assert pins_in_shelf(page)==old
        if os.getenv('SONAR_EVIDENCE_DIR'):
            page.screenshot(path=f"{os.environ['SONAR_EVIDENCE_DIR']}/handoff-1297-{theme}.png")
        page.evaluate("testPins(2);testOffer({title:'Silver Lines from North Avenue '.repeat(8),queueCount:20})")
        expanded, _=geometry(page,2)
        old=pins_in_shelf(page)
        queue.click(); expect(page.locator('.pane-slot .pane')).to_be_visible()
        compact, _=geometry(page,2)
        assert abs(compact['x']-expanded['x'])<=1 and compact['width']+30<expanded['width'], (compact,expanded)
        assert pins_in_shelf(page)==old

        page.set_viewport_size({'width':920,'height':820})
        page.evaluate("testPins(3);testOffer({title:'Very long track title that cannot fit on a single tile '.repeat(5),queueCount:20})")
        tight, _=geometry(page,3)
        shelf=page.locator('.pins').bounding_box()
        assert abs(tight['x']+tight['width']-shelf['x']-shelf['width'])<=1 and detail.evaluate(headless_text_clipped), (tight,shelf)
        assert tooltip(detail)==detail.text_content()
        print(f'{theme}: 1297px {short["width"]:.0f} → {roomy["width"]:.0f}px at x={roomy["x"]:.0f}; queue {expanded["width"]:.0f} → {compact["width"]:.0f}px; 920px full tooltip')
        queue.click(); expect(page.locator('.pane-slot .pane')).to_have_count(0)
        page.evaluate('testOffer()')

    for width in (1500,1297,1280,960,920):
        # A fresh entry per width keeps the browser fixture bounded; within
        # each one, opening the queue and changing pin count still update live.
        page.close()
        page=open_home(browser,width)
        resume=page.get_by_role('button',name='Продолжить с iPhone',exact=True)
        queue=queue_button(page)
        for n in (0,1,2,3,4,5,1):
            page.evaluate('n=>testPins(n)', n)
            expect(page.locator(".pins .pin")).to_have_count(n)
            closed, cols_closed=geometry(page,n)
            old=pins_in_shelf(page)
            queue.click(); expect(page.locator('.pane-slot .pane')).to_be_visible()
            opened, cols_open=geometry(page,n)
            if n<=cols_open or cols_open==cols_closed:
                assert pins_in_shelf(page)==old,(width,n,old,pins_in_shelf(page))
            queue.click(); expect(page.locator('.pane-slot .pane')).to_have_count(0)
            if width==1297 and 1<=n<=3:
                action_title = resume.locator('b')
                assert action_title.evaluate('e=>{const r=new Range();r.selectNodeContents(e);return r.getClientRects().length===1}'), 'iPhone label wraps'
                assert abs(closed['height']-old[0][3])<=1, (closed,old)
                print(f'{width}px, {n} pins: {closed["width"]:.0f}px handoff directly in grid at x={closed["x"]:.0f}')

    page.close()
    page=open_home(browser,920)
    resume=page.get_by_role('button',name='Продолжить с iPhone',exact=True)
    queue=queue_button(page)
    page.evaluate('testPins(0)')
    expect(page.locator('.pins h2')).to_have_count(0)
    expect(resume).to_be_visible()
    page.evaluate('clearOffer()'); expect(page.locator('.pins')).to_be_hidden()
    page.evaluate('testOffer()'); expect(resume).to_be_visible()
    page.evaluate('testPins(3)')

    # Real App capture hook: both buttons keep Enter and Space local while
    # ordinary Home controls still allow Space to pause/play globally.
    dismiss=page.locator('.resume').get_by_role('button',name='Скрыть',exact=True)
    for key in ('Enter','Space'):
        expect(resume).to_be_visible()
        resume.focus(); expect(resume).to_be_focused(); page.keyboard.press('Tab'); expect(dismiss).to_be_focused()
        dismiss.press(key); expect(resume).to_have_count(0); expect(page.locator('.pins h2')).to_be_focused()
        assert page.evaluate('resumeCalls.length')==0
        assert page.evaluate('playbackToggles')==0
        page.evaluate('testOffer()')
    for count,key in enumerate(('Enter','Space'),start=1):
        expect(resume).to_be_visible()
        resume.focus(); page.keyboard.press(key); expect(resume).to_have_count(0)
        assert page.evaluate('resumeCalls')==[{'ref':'sc:999','caption':'Продолжено с iPhone','position':18000}]*count
        expect(page.locator('.pins h2')).to_be_focused()
        page.evaluate('testOffer()')
    page.evaluate('testPins(0)')
    dismiss.focus(); dismiss.press('Space'); expect(page.locator('.hero .listen')).to_be_focused()
    assert page.evaluate('resumeCalls.length')==2
    assert page.evaluate('playbackToggles')==0
    page.keyboard.press('Space')
    assert page.evaluate('playbackToggles')==1

    # A translated label and an unbroken device name must both wrap. Detailed track title
    # may ellipsize visually, but remains available as the full tooltip/accessible description.
    page.evaluate('testPins(5);testFont(22)')
    device='MacBookБеспроводнаяМузыкальнаяСтанция'*3
    track='TrackWithAVeryLongEditionName'*5
    page.set_viewport_size({'width':880,'height':820})
    queue.click(); expect(page.locator('.pane-slot .pane')).to_be_visible()
    for lang, template in TITLE.items():
        page.evaluate('([lang,name,title])=>{testLocale(lang);testOffer({platform:"windows",name,title})}',[lang,device,track])
        action=page.get_by_role('button',name=template.format(device),exact=True)
        expect(action).to_be_visible()
        expect(action).to_have_accessible_description(f'{track} · Контур')
        assert tooltip(action.locator('small'))==f'{track} · Контур'
        expect(action.locator('b')).to_have_text(template.format(device))
        assert action.locator('b').evaluate("e=>getComputedStyle(e).whiteSpace==='normal' && e.clientHeight>2*parseFloat(getComputedStyle(e).fontSize)")
        geometry(page,5)
    print('Handoff: fallback at real width, no phantom pins, keyboard focus, 1 resume, 1 dismiss, 6 locales and long text passed.')
    browser.close()
