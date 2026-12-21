"""Against npm run dev: SONAR_FIXTURE=http://127.0.0.1:5173 python tests/home-controls/smoke.py.
Real Home/MiniPlayer/SidePane with a deterministic local catalog.
Also works against a production build whose HTML entry is tests/home-controls/fixture.html.
"""
import os
from playwright.sync_api import expect, sync_playwright

ORIGIN = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')

def area(locator):
    return locator.evaluate_all('els=>els.map(e=>{const r=e.getBoundingClientRect();return [Math.round(r.x),Math.round(r.y),Math.round(r.width)]})')


def wheel_event(row, dy, dx=0, ctrl=False):
    return row.evaluate('''(e, [dy,dx,ctrl])=>{const w=new WheelEvent('wheel',{deltaY:dy,deltaX:dx,ctrlKey:ctrl,bubbles:true,cancelable:true});e.dispatchEvent(w);return w.defaultPrevented}''', [dy, dx, ctrl])


def test_wheel(page, row):
    row.evaluate("e=>{e.scrollIntoView({block:'center'});e.scrollLeft=0}")
    row.hover()
    scroller=page.locator('main.card > .scroll')
    before=scroller.evaluate('e=>e.scrollTop')
    assert before>0
    page.mouse.wheel(0,-120)  # Actual edge event bubbles back to the vertical page.
    page.wait_for_function('([e,before])=>e.scrollTop<before',arg=[scroller.element_handle(),before])
    row.scroll_into_view_if_needed()
    assert not wheel_event(row,-90) and not wheel_event(row,100,0,True) and not wheel_event(row,0,110)
    assert wheel_event(row,110)
    page.wait_for_function('e=>e.scrollLeft>100',arg=row.element_handle())
    page.wait_for_function('e=>Math.abs(e.scrollLeft-132)<=1',arg=row.element_handle())
    assert wheel_event(row,-110)
    page.wait_for_function('e=>e.scrollLeft===0',arg=row.element_handle())
    row.evaluate('e=>e.scrollLeft=e.scrollWidth')
    assert not wheel_event(row,120)


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--disable-dev-shm-usage','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page = browser.new_page(viewport={'width':1500,'height':920},locale='ru-RU',reduced_motion='reduce')
    page.goto(ORIGIN+'/tests/home-controls/fixture.html',wait_until='commit',timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    page.evaluate("window.seedHome()")
    releases=page.locator('section.block').filter(has=page.get_by_role('heading',name='Свежие релизы',exact=True))
    page.evaluate('archiveOnly()')
    expect(releases.locator('.empty')).to_be_visible()
    expect(releases.get_by_text('GTA 666 GOLDEN EDITION')).to_have_count(0)
    page.evaluate('testTracks(42)')
    expect(releases.locator('.shelf')).to_be_visible()
    pins=page.locator('.pins .pin')
    expect(page.locator('.handoff .resume')).to_be_visible()
    expect(pins.first).to_be_visible()
    assert pins.count() >= 3
    queue=page.locator('.player-slot').get_by_role('button',name='Очередь',exact=True)
    page.evaluate("document.fonts.ready"); page.wait_for_timeout(600)
    before=area(pins)
    queue.click(); expect(page.locator('.pane-slot .pane')).to_be_visible()
    page.wait_for_timeout(400)
    assert area(pins)==before, (before,area(pins),page.locator("main.card > .scroll").bounding_box())
    pane=page.locator('.pane-slot .pane').bounding_box()
    assert max(x+w for x,_,w in before)<pane['x']
    pane_body=page.locator('.pane-slot .body')
    main_scroll=page.locator('main.card > .scroll')
    main_top=main_scroll.evaluate('e=>e.scrollTop')
    pane_body.hover(); page.mouse.wheel(0,240)
    page.wait_for_function('e=>e.scrollTop>0',arg=pane_body.element_handle())
    assert main_scroll.evaluate('e=>e.scrollTop')==main_top
    page.set_viewport_size({'width':990,'height':920}); page.wait_for_timeout(350)
    narrow=area(pins)
    assert len({y for _,y,_ in narrow})>len({y for _,y,_ in before}) or len({x for x,_,_ in narrow})<len({x for x,_,_ in before})
    assert page.locator('main.card > .scroll').evaluate('e=>e.scrollWidth<=e.clientWidth+1')
    queue.click(); page.set_viewport_size({'width':1100,'height':920})
    page.evaluate('''window.menuMotion=[]; for(const type of ['introstart','outrostart']) {
      document.addEventListener(type, e=>{
        if(e.target.matches('[data-local-menu=wave]')) menuMotion.push([type,e.target.getAttribute('aria-label')])
      },true)
    }''')
    for theme in ['dark','light']:
        page.evaluate('t=>window.testTheme(t)',theme)
        mood=page.get_by_role('button',name='Настроение Sonar Mix',exact=True); mood.click()
        panel=page.get_by_role('dialog',name='Настроение Sonar Mix')
        sleep=panel.get_by_role('button',name='Сон',exact=True); focus=panel.get_by_role('button',name='Концентрация',exact=True)
        sleep.click(); expect(sleep).to_have_attribute('aria-pressed','true')
        focus.focus(); focus.press('Enter'); expect(focus).to_have_attribute('aria-pressed','true'); expect(sleep).to_have_attribute('aria-pressed','false')
        assert sleep.evaluate("e=>getComputedStyle(e).borderTopStyle==='solid'&&getComputedStyle(e).borderTopWidth==='1px'")
        expect(focus).to_be_focused()
        assert focus.evaluate('e=>getComputedStyle(e).outlineWidth==="2px" && getComputedStyle(e).outlineStyle==="solid"')
        assert focus.evaluate('e=>getComputedStyle(e).backgroundColor') != sleep.evaluate('e=>getComputedStyle(e).backgroundColor')
        focus.press('Escape'); expect(mood).to_be_focused()
        music=page.get_by_role('button',name='Подбор музыки',exact=True); music.click()
        choices=page.get_by_role('dialog',name='Подбор музыки').locator('[data-discovery]'); choices.first.click()
        expect(choices.first).to_have_attribute('aria-pressed','true')
        expect(choices.first.locator('svg')).to_have_count(0)
        choices.first.press('Escape')
    page.wait_for_function('menuMotion.filter(([t])=>t==="introstart").length>=4 && menuMotion.filter(([t])=>t==="outrostart").length>=4')
    page.evaluate("window.menuMotion=[]")
    # Switch while the first panel is still leaving: old choices cannot accept a click
    # or focus, and the incoming dialog is not clipped by the greeting container.
    page.emulate_media(reduced_motion='no-preference')
    page.get_by_role('button',name='Настроение Sonar Mix',exact=True).click()
    page.get_by_role('dialog',name='Настроение Sonar Mix').get_by_role('button',name='Сон',exact=True).wait_for()
    page.wait_for_timeout(240)
    fading=page.evaluate("""async () => {
      const first=document.querySelector('[data-local-menu=wave]')
      document.querySelector('button[aria-label="Подбор музыки"]').click()
      await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))
      return {out:first.isConnected && first.inert, animation:first.getAnimations().length>0}
    }""")
    assert fading['out'] and fading['animation'], fading
    panel=page.get_by_role('dialog',name='Подбор музыки')
    first=panel.locator('[data-discovery]').first; expect(first).to_be_visible()
    assert first.evaluate("e=>{const r=e.getBoundingClientRect();return e.contains(document.elementFromPoint(r.left+r.width/2,r.top+r.height/2))}")
    page.locator('.hero h1').click()
    expect(panel).to_be_hidden()
    assert page.evaluate("menuMotion.filter(e=>e[0]==='introstart').map(e=>e[1])") == ['Настроение Sonar Mix','Подбор музыки']
    assert page.evaluate("menuMotion.filter(e=>e[0]==='outrostart').map(e=>e[1])") == ['Настроение Sonar Mix','Подбор музыки']
    page.emulate_media(reduced_motion='reduce')
    rows=[page.locator('section.block').filter(has=page.get_by_role('heading',name=name,exact=True)).locator('.shelf .row') for name in ['Свежие релизы','Похоже на']]+[page.locator('.recent ol')]
    expect(rows[-1].locator('li')).to_have_count(30)
    for row in rows: test_wheel(page,row)
    page.evaluate('window.testTracks(1)')
    for row in rows:
        assert row.evaluate('e=>e.scrollWidth<=e.clientWidth+1')
        assert not wheel_event(row,120) and not wheel_event(row,-120)
    print('Home: stable pins/handoff, independent queue, narrow layout, dark/light choices, keyboard, three shelves and edge chaining passed.')
    browser.close()
