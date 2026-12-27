"""Actual Sonar Mix dialog with local synthetic Home, no external services or playback."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5173").rstrip("/")
assert urlsplit(base).hostname in ("127.0.0.1", "localhost", "::1")
out = Path(sys.argv[1]) if len(sys.argv) > 1 else None
if out:
    out.mkdir(parents=True, exist_ok=True)

cases = [
    (1280, 720, 1, 'dark', 'ru', 'no-preference'),
    (1340, 1240, 1, 'light', 'ru', 'reduce'),
    (1920, 1080, 1, 'dark', 'ru', 'reduce'),
    (1240, 800, 1, 'light', 'ru', 'no-preference'),
    (360, 730, 1, 'dark', 'ru', 'reduce'),
    (520, 730, 1, 'light', 'de', 'reduce'),
    (1280, 720, 1.25, 'dark', 'de', 'no-preference'),
]
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--disable-gpu', '--mute-audio'])
    page = browser.new_page()
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base + '/tests/home-player-polish/fixture.html', wait_until='commit', timeout=150000)
    page.wait_for_function("typeof window.polish === 'function'", timeout=150000)
    trigger = page.locator('.hero .trigger[aria-haspopup=dialog]')
    dialog = page.locator('[data-local-menu=wave]')
    for w,h,zoom,theme,lang,motion in cases:
        page.set_viewport_size(dict(width=w, height=h))
        page.emulate_media(reduced_motion=motion)
        page.evaluate("""async ([theme,zoom,lang]) => {
          polish(theme, 'crimson', zoom, 16, lang)
          const {settings}=await import('/src/lib/settings.svelte.ts')
          settings.set('appearance.animations', true)
          const {wave}=await import('/src/player/my-wave.svelte.ts')
          wave.setSource(null)
          await document.fonts.ready
        }""", [theme, zoom, lang])
        trigger.press('Enter')
        expect(dialog).to_be_visible()
        expect(dialog.locator('.moods button[aria-pressed=true]')).to_be_focused()
        page.wait_for_function("""() => {
          const n=document.querySelector('[data-local-menu=wave]')
          return n && n.getAnimations().every(x => x.playState!=='running')
        }""")
        dims = dialog.evaluate("""n => {
          const box=e=>e.getBoundingClientRect()
          const {left,right,top,bottom}=box(n)
          const a=box(n.querySelector('h3')), b=box(n.querySelectorAll('h3')[1]), main=box(n.closest('main'))
          return {aligned:Math.abs(a.top-b.top)<2&&b.left>a.right, inside:left>=Math.max(0,main.left)-1&&right<=Math.min(innerWidth,main.right)+1&&top>=Math.max(0,main.top)-1&&bottom<=Math.min(innerHeight,main.bottom)+1,
            width:n.offsetWidth,height:n.offsetHeight,x:n.scrollWidth-n.clientWidth,y:n.scrollHeight-n.clientHeight}
        }""")
        print(w, h, zoom, theme, lang, dims, flush=True)
        assert dims['inside'] and dims['x'] <= 1 and dims['width'] <= 625
        assert dims['aligned'] == (w >= 1240)
        if w >= 1240:
            assert dims['y'] <= 2, dims
        if out:
            page.screenshot(path=out / f'after-{w}-{zoom}-{lang}.png')

        source = dialog.locator('[data-select=wave-source]')
        source.press('Enter')
        expect(dialog.get_by_role('listbox')).to_be_visible()
        page.keyboard.press('Escape')
        expect(source).to_be_focused()
        expect(dialog).to_be_visible()
        source.press('Enter')
        dialog.get_by_role('option', name='YouTube Music', exact=True).press('Enter')
        expect(source).to_contain_text('YouTube Music')
        expect(source).to_be_focused()
        if w >= 1240:
            expect(dialog.locator('.reset')).to_be_in_viewport()
        dialog.locator('[data-discovery]').last.press('Space')
        expect(dialog.locator('[data-discovery]').last).to_have_attribute('aria-pressed','true')
        page.keyboard.press('Escape')
        expect(trigger).to_be_focused()
        expect(dialog).to_have_count(0)
        trigger.press('Enter')
        expect(source).to_contain_text('YouTube Music')
        dialog.locator('.reset').press('Enter')
        expect(trigger).to_be_focused()
        expect(dialog).to_have_count(0)
        assert not errors, errors
    browser.close()
