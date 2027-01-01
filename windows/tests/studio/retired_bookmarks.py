"""The retired track bookmark action is absent; old local data is untouched."""
import json
import os
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright, expect


BASE = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(BASE).hostname == '127.0.0.1'
KEY = 'sonar.track-bookmarks.v1.guest'
OLD = json.dumps([{'label': 'Synthetic old record', 'positionMs': 63000}], ensure_ascii=False)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport=dict(width=1280, height=720), reduced_motion='reduce')
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((BASE+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.add_init_script(f'localStorage.setItem({json.dumps(KEY)}, {json.dumps(OLD)})')
    page.goto(BASE+'/tests/studio/layers.html', wait_until='commit')
    page.wait_for_function('window.layers && window.fixture?.settings.loaded', timeout=90000)
    run = page.evaluate
    run("""()=> {
      studio.setup()
      layers.account.checked=true
      fixture.settings.verifiedProfileStamp=()=> 'test'
      const p=fixture.player
      const el=p.media
      Object.defineProperties(el,{currentTime:{value:63,writable:true},duration:{value:120},src:{value:'test'},readyState:{value:4}})
      p.entryIds=p.order.map(i=>i+1)
      p.rateSource={el,ref:p.current.ref}
      p.positionMs=63000
      p.durationMs=120000
      fixture.lyrics.open()
    }""")
    page.locator('.g-btn.more').first.click()
    expect(page.get_by_role('menuitem', name='Настроение трека', exact=True)).to_be_visible()
    expect(page.get_by_role('menuitem', name='Закладки трека', exact=True)).to_have_count(0)
    expect(page.locator('dialog.bookmarks')).to_have_count(0)
    assert run('!( "bookmarkSource" in fixture.player )')
    assert run('fixture.player.positionMs === 63000 && !fixture.player.playing')
    page.keyboard.press('Escape')
    run('layers.account.sessionGeneration++')
    assert run('key=>localStorage.getItem(key)', KEY) == OLD
    assert not errors, errors
    browser.close()
    print('PASS: retired track bookmark absent, neighboring menu preserved, old localStorage unchanged')
