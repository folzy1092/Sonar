"""Run Vite, then this Playwright test. Real release rows, local fixture data; zero media/network.
SONAR_FIXTURE=http://127.0.0.1:5173 SONAR_CHROMIUM=/path/to/chromium python tests/releases-icons/smoke.py
"""
import os
from playwright.sync_api import expect, sync_playwright

ORIGIN = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
count = 0
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=[
        '--no-sandbox','--disable-dev-shm-usage'])
    for surface in ('classic','echo'):
        for tone in ('warm','cold'):
            for w,h,scale in ((1280,720,1),(1240,1240,1.25),(1340,1240,1),(1920,1080,1)):
                c = browser.new_context(viewport={'width':w,'height':h},device_scale_factor=scale,
                                        locale='ru-RU',reduced_motion='reduce')
                page = c.new_page()
                errors=[]
                page.on('pageerror', lambda e: errors.append(str(e)))
                page.route('**/*',lambda route:route.continue_() if route.request.url.startswith((ORIGIN+'/', 'data:', 'blob:')) else route.abort())
                page.goto(f'{ORIGIN}/tests/releases-icons/fixture.html?surface={surface}&tone={tone}', wait_until='networkidle')
                opener=page.get_by_role('button',name='Новинки',exact=True)
                opener.click()
                panel=page.get_by_role('dialog',name='Новинки')
                rows=panel.locator('.entry > button.row')
                expect(rows).to_have_count(2)
                # No nested controls; the entire row is a single keyboard/mouse target.
                for i,icon in enumerate(('play','disc')):
                    row=rows.nth(i)
                    expect(row.locator(f'.action svg.i-{icon}')).to_have_count(1)
                    expect(row.locator('.action')).to_have_attribute('aria-hidden','true')
                    expect(row.locator('button')).to_have_count(0)
                    metrics=row.evaluate('''r=>{const box=r.getBoundingClientRect(), action=r.querySelector('.action').getBoundingClientRect(),
                        svg=r.querySelector('.action svg').getBoundingClientRect(), text=r.querySelector('.txt').getBoundingClientRect(),
                        title=r.querySelector('.t'); return {height:box.height, slot:action.width, glyph:svg.width, noOverlap:text.right<=svg.left,
                        clipped:title.clientWidth<title.scrollWidth, ellipsis:getComputedStyle(title).textOverflow}}''')
                    assert metrics['height']>=44 and metrics['slot']==32 and metrics['glyph']==20 and metrics['noOverlap'],metrics
                    if i==1: assert metrics['clipped'] and metrics['ellipsis']=='ellipsis',metrics
                rows.first.hover()
                rows.first.focus()
                expect(rows.first).to_be_focused()
                rows.first.press('Enter')
                expect(panel).to_be_hidden()
                assert page.evaluate('window.auditOpened')==['single']
                opener.click()
                rows.nth(1).click()
                expect(panel).to_be_hidden()
                assert page.evaluate('window.auditOpened')==['single','album']
                assert not errors,errors
                count += 1
                print(f'{surface} {tone} {w}×{h} @{scale}: OK', flush=True)
                c.close()
    browser.close()
print(f'PASS: {count} release popover cases, vector glyphs, fixed slot, ellipsis, keyboard and item semantics')
