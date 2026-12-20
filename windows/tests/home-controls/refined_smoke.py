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

def no_overflow(p):
    for selector in ('main.card > .scroll', '.pins', '.handoff .resume-main', '.handoff .text b'):
        assert p.locator(selector).evaluate('e=>e.scrollWidth<=e.clientWidth+1'), selector

def settled(p):
    p.evaluate('document.fonts.ready')
    p.wait_for_function('[document.querySelector("main.card > .scroll"), ...document.querySelectorAll(".pins li")].every(e=>e.getAnimations().every(a=>a.playState==="finished"))')

def geometry(p, wide):
    settled(p)
    resume = p.locator('.handoff .resume').bounding_box()
    layout = p.locator('.pins .pins-layout').bounding_box()
    first = p.locator('.pins .pin').first.bounding_box()
    last = max(y+h for _,y,_,h in pins_geometry(p))
    if wide:
        assert abs(first['y']-resume['y']) <= 1, (first, resume)
        pins = pins_geometry(p)
        if len(pins) == 1:
            gap = p.locator('.pins .pins-layout').evaluate('e=>parseFloat(getComputedStyle(e).columnGap)')
            assert abs(resume['x'] - (first['x']+first['width']+gap)) <= 1, (first, resume, gap)
        else:
            assert abs(layout['x']+layout['width']-resume['x']-resume['width']) <= 1, (layout, resume)
            assert resume['x'] >= max(x+w for x,_,w,_ in pins)+15, resume
    else:
        assert resume['y'] >= last+11, (last, resume)
        assert abs(first['x']-resume['x'])<=1, resume
    if p.locator('.pane-slot .pane').count():
        pane=p.locator('.pane-slot .pane').bounding_box()
        assert resume['x']+resume['width'] < pane['x'], (pane,resume)
    no_overflow(p)
    return resume,first

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page = browser.new_page(viewport={'width':1500,'height':920},locale='ru-RU',timezone_id='UTC',reduced_motion='reduce')
    page.clock.set_fixed_time(datetime.fromisoformat('2026-12-20T14:00:00+00:00'))
    page.goto(base+'/tests/home-controls/fixture.html',wait_until='commit',timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    page.evaluate("seedHome().then(()=>{sampleHome();mockResume()})")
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
    queue=page.locator('.player-slot').get_by_role('button',name='Очередь',exact=True)

    for width in (1500,1297,1280,960,920):
        page.set_viewport_size({'width':width,'height':920})
        for n in (1,2,3,5,1):
            page.evaluate('n=>testPins(n)', n)
            expect(page.locator(".pins .pin")).to_have_count(n)
            closed,_=geometry(page,width>=1280 or n<=2)
            old=pins_geometry(page)
            queue.click(); expect(page.locator('.pane-slot .pane')).to_be_visible()
            opened,_=geometry(page,width==1500 or width in (1297,1280) and n<=2)
            if width>=1280:
                assert pins_geometry(page)==old,(width,n,old,pins_geometry(page))
            queue.click(); expect(page.locator('.pane-slot .pane')).to_have_count(0)
            if width==1500:
                print(f'{width}px, {n} pins: top aligned with queue open and closed, pins unchanged; handoff x {closed["x"]:.0f} → {opened["x"]:.0f}')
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
        expect(action.locator('small')).to_have_attribute('title',f'{track} · Контур')
        expect(action.locator('b')).to_have_text(template.format(device))
        assert action.locator('b').evaluate("e=>getComputedStyle(e).whiteSpace==='normal' && e.clientHeight>2*parseFloat(getComputedStyle(e).fontSize)")
        geometry(page,False)
    print('Handoff: fallback at real width, no phantom pins, keyboard focus, 1 resume, 1 dismiss, 6 locales and long text passed.')
    browser.close()
