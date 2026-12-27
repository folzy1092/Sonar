"""Measure the production release/history popovers with synthetic data. --baseline expects the regression.
Set SONAR_FIXTURE to local Vite origin, SONAR_CHROMIUM to browser binary and (optional)
SONAR_SCREENSHOTS to an existing evidence directory. Nothing goes to the media providers.
"""
import argparse
import os
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

parser = argparse.ArgumentParser()
parser.add_argument('--baseline', action='store_true')
baseline = parser.parse_args().baseline
origin = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
assert origin.startswith('http://127.0.0.1:')
capture = os.environ.get('SONAR_SCREENSHOTS')
# Freeze real cascade keyframes at deterministic points; gather layout numbers from WebView-compatible Blink.
sample = """(rows, time) => {
 let animations = [...rows.children].flatMap(e => e.getAnimations()).filter(a=>a.animationName?.includes('cascade'));
 for(const a of animations){a.pause();a.currentTime=time}
 const row=rows.firstElementChild;
 return {over: rows.scrollHeight - rows.clientHeight, width: row.offsetWidth, gutter: rows.offsetWidth - rows.clientWidth,
    count: animations.length, opacity: +getComputedStyle(row).opacity, time:getComputedStyle(row).animationDuration}
}"""

def short_case(page, hist, suffix):
    opener = page.get_by_role('button', name='История прослушивания' if hist else 'Новинки', exact=True)
    opener.click()
    dialog = page.get_by_role('dialog')
    if not hist:
        toggle = dialog.get_by_role('button', name='Непросмотренные')
        toggle.click()
        expect(dialog.get_by_role('status')).to_have_text('Нет совпадений с фильтрами')
        toggle.click()
    rows = dialog.locator('.rows')
    start = rows.evaluate(sample, 60)
    if capture:
        dialog.screenshot(path=str(Path(capture)/f'{suffix}-during.png'), animations='allow')
    end = rows.evaluate(sample, 900)
    if capture:
        dialog.screenshot(path=str(Path(capture)/f'{suffix}-after.png'), animations='allow')
    assert start['count']==2 and 0 < start['opacity'] < 1 and end['opacity']==1,(start,end)
    assert end['over']==0,end
    if baseline:
        assert start['gutter']>end['gutter'] and start['width']<end['width'] and start['over']>0,(start,end)
    else:
        assert start['over']==0 and (start['width'],start['gutter'])==(end['width'],end['gutter']),(start,end)
    print(suffix,start,end,flush=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),ignore_default_args=['--hide-scrollbars'], args=['--disable-dev-shm-usage','--no-sandbox'])
    for width,surface,tone in [(1280,'echo','warm'),(540,'classic','cold')]:
        for hist in (False,True):
            page = browser.new_page(viewport={'width':width,'height':720})
            page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((origin+'/', 'data:', 'blob:')) else r.abort())
            url = f"{origin}/tests/releases-icons/fixture.html?surface={surface}&tone={tone}&mode={'light' if surface=='classic' else 'dark'}" + ('&history=1' if hist else '')
            page.goto(url,wait_until='networkidle')
            short_case(page,hist,f"{'history' if hist else 'news'}-{surface}-{width}")
            page.close()
    if not baseline:
        for mode in ('full','system-reduce','app-off'):
            for hist in (False,True):
                page=browser.new_page(viewport={'width':540,'height':558}, has_touch=True, reduced_motion='reduce' if mode=='system-reduce' else 'no-preference')
                page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((origin+'/', 'data:', 'blob:')) else r.abort())
                page.goto(f"{origin}/tests/releases-icons/fixture.html?long=1"+('&history=1' if hist else '')+('&motion=off' if mode=='app-off' else ''),wait_until='networkidle')
                page.get_by_role('button',name='История прослушивания' if hist else 'Новинки',exact=True).click()
                rows=page.locator('.rows')
                buttons=rows.locator('button')
                expect(buttons).to_have_count(30)
                assert rows.evaluate('e=>e.scrollHeight>e.clientHeight')
                if mode!='full':
                    assert rows.locator(':scope > :first-child').evaluate('e=>getComputedStyle(e).animationDuration')=='0s'
                rows.hover()
                page.mouse.wheel(0,200)
                page.wait_for_function("document.querySelector('.rows').scrollTop > 0")
                if mode=='full':
                    rows.evaluate('e=>e.scrollTop=0')
                    # Real touch scroll in the popover, not a JS scrollTop assignment.
                    cdp=page.context.new_cdp_session(page)
                    box=rows.bounding_box()
                    x,y=box['x']+box['width']/2,box['y']+box['height']-12
                    cdp.send('Input.dispatchTouchEvent',{'type':'touchStart','touchPoints':[{'x':x,'y':y}]})
                    for delta in (12,30,50,80,110,140):
                        cdp.send('Input.dispatchTouchEvent',{'type':'touchMove','touchPoints':[{'x':x,'y':y-delta}]})
                    cdp.send('Input.dispatchTouchEvent',{'type':'touchEnd','touchPoints':[]})
                    page.wait_for_function("document.querySelector('.rows').scrollTop > 0")
                buttons.first.focus()
                for _ in range(29): page.keyboard.press('Tab')
                expect(buttons.last).to_be_focused()
                assert buttons.last.evaluate("b=>b.getBoundingClientRect().bottom<=b.closest('.rows').getBoundingClientRect().bottom+1")
                page.keyboard.press('Escape')
                expect(page.get_by_role('dialog')).to_be_hidden()
                page.close()
    browser.close()
print('PASS: popover geometry on short feeds; ' + ('original overflow captured' if baseline else 'long list, wheel, touch, keyboard and reduced motion'))
