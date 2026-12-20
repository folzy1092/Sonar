"""Recent at the real Home entry: hidden track, live horizontal scroll and Tab."""
import os
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), ignore_default_args=['--hide-scrollbars'], args=[
        '--disable-gpu', '--disable-webgl', '--no-proxy-server',
        '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost',
    ])
    page = browser.new_page(viewport={'width': 1297, 'height': 820}, locale='ru-RU', reduced_motion='reduce')
    page.goto(base+'/tests/home-controls/fixture.html', wait_until='commit', timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    page.evaluate('seedHome()')
    row = page.locator('.recent ol')
    expect(row.locator('li')).to_have_count(30)
    assert row.evaluate("e=>getComputedStyle(e).scrollbarWidth==='none' && getComputedStyle(e,'::-webkit-scrollbar').display==='none'")
    assert row.evaluate('e=>e.scrollWidth>e.clientWidth')

    row.evaluate("e=>{e.scrollIntoView({block:'center'});e.scrollLeft=0}")
    row.hover()
    screen = page.locator('main.card > .scroll')
    before = screen.evaluate('e=>e.scrollTop')
    assert before>0
    page.mouse.wheel(0, -120)  # left edge does not trap vertical scrolling
    page.wait_for_function('([e,before])=>e.scrollTop<before', arg=[screen.element_handle(),before])

    row.scroll_into_view_if_needed(); row.hover()
    page.mouse.wheel(140, 0)  # real horizontal scroll input (trackpad)
    page.wait_for_function('e=>e.scrollLeft>100', arg=row.element_handle())
    row.evaluate('e=>e.scrollLeft=0')
    page.mouse.wheel(0, 120)  # wheel converted to horizontal by the usual action
    page.wait_for_function('e=>e.scrollLeft===144', arg=row.element_handle())

    row.evaluate("e=>{e.scrollIntoView({block:'center'});e.scrollLeft=0}")
    boundary = row.evaluate("e=>[...e.children].findIndex(x=>x.offsetLeft>=e.firstElementChild.offsetLeft+e.clientWidth-1)")
    assert boundary>0
    row.locator('li').nth(boundary-1).locator('.more').focus()
    page.keyboard.press('Tab')
    expect(row.locator('li').nth(boundary).locator('button.cover')).to_be_focused()
    assert row.evaluate('e=>e.scrollLeft>0')
    print('Recent: CSS scrollbar hidden, native trackpad/wheel, page edge and Tab to offscreen track passed.')
    browser.close()
