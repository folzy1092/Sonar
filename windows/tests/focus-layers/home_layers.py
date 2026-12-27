"""WIN-U4-01/02/03: real Home, Rail and PlaylistPage; intercepted playback and local fixtures only."""
import argparse
import os
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

args = argparse.ArgumentParser()
args.add_argument('--baseline', action='store_true', help='measure the three known failures before the fix')
baseline = args.parse_args().baseline
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
assert urlsplit(base).hostname in ('127.0.0.1','localhost','::1')

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--disable-gpu','--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='no-preference')
    page.set_default_navigation_timeout(150000)
    page.set_default_timeout(60000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/home-controls/fixture.html', wait_until='commit')
    page.locator('.hero .listen').wait_for(timeout=150000)
    page.evaluate("""async () => {
      await seedHome()
      const {wave} = await import('/src/player/my-wave.svelte.ts')
      window.plays=0
      wave.toggle=()=>{plays++}
    }""")
    mix=page.get_by_role('button', name='Подбор музыки', exact=True)
    play=page.locator('.hero .listen')
    friends=page.get_by_role('button', name='Друзья', exact=True)
    def is_open(button):
        return button.get_attribute('aria-expanded') == 'true'
    for i in range(3):
        page.evaluate('plays=0')
        mix.click()
        expect(mix).to_have_attribute('aria-expanded','true')
        play.click()
        expect(mix).to_have_attribute('aria-expanded','false')
        first=page.evaluate('plays')
        play.click()
        total=page.evaluate('plays')
        print(f'U4-01 {i+1}: first={first} total={total}', flush=True)
        assert (first,total)==((1,2) if baseline else (0,1))
    for reverse in (False,True):
        for i in range(3):
            lower, upper = (friends,mix) if reverse else (mix,friends)
            lower.click()
            upper.focus()
            page.keyboard.press('Enter')
            expect(lower).to_have_attribute('aria-expanded','true')
            expect(upper).to_have_attribute('aria-expanded','true')
            page.keyboard.press('Escape')
            print(f'U4-02 {reverse=} {i+1}: lower={is_open(lower)} upper={is_open(upper)}', flush=True)
            assert is_open(lower) != baseline and not is_open(upper)
            if not baseline:
                expect(upper).to_be_focused()
                page.keyboard.press('Escape')
                expect(lower).to_have_attribute('aria-expanded','false')
                expect(lower).to_be_focused()
    def back():
        cdp=page.context.new_cdp_session(page)
        try:
            for typ, buttons in [('mousePressed',8),('mouseReleased',0)]:
                cdp.send('Input.dispatchMouseEvent', {'type':typ,'button':'back','buttons':buttons,'x':5,'y':5,'clickCount':1})
        finally:
            cdp.detach()
    if not baseline:
        # Hold contact on the actual play target, then release after blur. The target
        # must not receive down, up or click; the next independent gesture plays once.
        page.evaluate("plays=0; window.inputEvents=[]; ['pointerdown','pointerup','click'].forEach(t=>document.querySelector('.hero .listen').addEventListener(t,()=>inputEvents.push(t)))")
        mix.click()
        box=play.bounding_box()
        page.mouse.move(box['x']+box['width']/2,box['y']+box['height']/2)
        page.mouse.down()
        assert is_open(mix) and page.evaluate('plays')==0
        page.evaluate("window.dispatchEvent(new Event('blur'))")
        page.mouse.up()
        expect(mix).to_have_attribute('aria-expanded','false')
        assert page.evaluate('inputEvents')==[]
        expect(mix).to_be_focused()
        play.click()
        assert page.evaluate('inputEvents')==['pointerdown','pointerup','click'] and page.evaluate('plays')==1
        # Reopen while the former transition is still settling. Back consumes only
        # the upper layer, not a navigation; tabbing out remains possible.
        mix.click()
        friends.focus()
        page.keyboard.press('Space')
        expect(friends).to_have_attribute('aria-expanded','true')
        back()
        expect(friends).to_have_attribute('aria-expanded','false')
        expect(mix).to_have_attribute('aria-expanded','true')
        expect(friends).to_be_focused()
        back()
        expect(mix).to_have_attribute('aria-expanded','false')
        expect(mix).to_be_focused()
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=120000)
    page.evaluate("""async () => {
      studio.setup()
      const {api,library,router}=listFixture
      const {settings}=fixture
      settings.verifiedProfileStamp=()=>'fixtureA'
      const lists=['a','b','c'].map(s=>({id:'pl_'+s,name:'Fixture '+s,hidden:false,tracks:[],track_count:0,duration_ms:0,owner:null,collaborators:[],covers:[]}))
      api.playlist=async id=>lists.find(l=>l.id===id)
      api.playlists=async()=>lists
      api.favorites=async()=>[]
      await library.refreshPlaylists()
      router.go('playlist','pl_a')
    }""")
    compare=page.get_by_role('button',name='Сравнить плейлисты',exact=True)
    dialog=page.get_by_role('dialog', name='Сравнить плейлисты')
    select=dialog.locator('[aria-haspopup="listbox"]')
    for i in range(3):
        compare.click()
        select.click()
        expect(dialog.get_by_role('listbox')).to_be_visible()
        page.keyboard.press('Escape')
        expect(select).to_be_focused()
        page.keyboard.press('Escape')
        expect(dialog).to_be_hidden()
        actual=page.evaluate('document.activeElement.tagName')
        print(f'U4-03 {i+1}: focus={actual}', flush=True)
        if baseline:
            assert actual=='BODY'
        else:
            expect(compare).to_be_focused()
    if not baseline:
        compare.click()
        select.click()
        expect(dialog.get_by_role('listbox')).to_be_visible()
        back()
        expect(select).to_be_focused()
        expect(dialog).to_be_visible()
        back()
        expect(dialog).to_be_hidden()
        expect(compare).to_be_focused()
        page.keyboard.press('Tab')
        assert page.evaluate("document.activeElement.tagName !== 'BODY'")
    browser.close()
