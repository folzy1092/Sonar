"""WIN-U4-01 shared contract: trusted outside gestures on both global context menus."""
import os
import argparse
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect
parser=argparse.ArgumentParser()
parser.add_argument('--baseline', action='store_true')
baseline=parser.parse_args().baseline
base=os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
assert urlsplit(base).hostname in ('127.0.0.1','localhost','::1')

with sync_playwright() as pw:
    br=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--disable-gpu','--mute-audio'])
    p=br.new_page(viewport={'width':1280,'height':720},reduced_motion='no-preference')
    p.set_default_timeout(60000)
    p.set_default_navigation_timeout(150000)
    p.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    p.goto(base+'/tests/home-controls/fixture.html',wait_until='commit')
    p.locator('.hero .listen').wait_for(timeout=150000)
    p.evaluate("""async() => {
        await seedHome()
        const {wave}=await import('/src/player/my-wave.svelte.ts')
        const {player}=await import('/src/player/player.svelte.ts')
        const {trackMenu}=await import('/src/lib/menu.svelte.ts')
        const {playlistMenu}=await import('/src/lib/playlist-menu.svelte.ts')
        window.plays=0; wave.toggle=()=>plays++;
        window.openTrackMenu=()=>trackMenu.open({track:player.current}, 1000,90)
        window.openPlaylistMenu=()=>playlistMenu.openFav(1000,90)
        window.input=[]
        const play=document.querySelector('.hero .listen')
        for(const t of ['pointerdown','mousedown','pointerup','mouseup','click']) play.addEventListener(t,()=>window.input.push(t))
    }""")
    play=p.locator('.hero .listen')
    menu=p.locator('[role=menu]:not([inert])')
    for name in ('Track','Playlist'):
        for i in range(3):
            p.evaluate('plays=0;input=[];open'+name+'Menu()')
            expect(menu).to_be_visible()
            play.click()
            expect(menu).to_have_count(0)
            first=p.evaluate('plays')
            assert first == int(baseline)
            if not baseline: assert p.evaluate('input') == []
            play.click()
            total=p.evaluate('plays')
            assert total == 1+int(baseline)
            print(name, i+1, 'first',first,'total',total,flush=True)
    if not baseline:
        p.evaluate('plays=0;openPlaylistMenu()')
        menu.get_by_role('menuitem',name='Экспорт').click()
        expect(menu.locator('.back')).to_be_visible()
        play.click()
        expect(menu).to_have_count(0)  # dismiss closes the menu, not just its submenu
        assert p.evaluate('plays')==0
        # The real ⋮ button is its own toggle, and repeated clicks work during outro.
        more=p.locator('.recent').get_by_role('button',name='Меню трека',exact=True).first
        more.click()
        expect(menu).to_be_visible()
        more.click()
        expect(menu).to_have_count(0)
        more.click()
        expect(menu).to_be_visible()
        p.keyboard.press('Escape')
        expect(menu).to_have_count(0)
        expect(more).to_be_focused()
        # A right-click outside an open menu must still open the new target context menu.
        # HomeRecent has the real oncontextmenu handler on its row.
        rows=p.locator('.recent li')
        p.evaluate('openTrackMenu()')
        expect(menu).to_be_visible()
        first_title=menu.locator('.head .meta > b').inner_text()
        # At x=1000 the current menu is on the other side of Home. Choose a
        # different row by title, not a row already under that menu.
        row=rows.filter(has_not=p.locator('.name',has_text=first_title)).first
        row.click(button='right')
        expect(menu).to_be_visible()
        expect(menu.locator('.head .meta > b')).not_to_have_text(first_title)
        p.keyboard.press('Escape')
        expect(menu).to_have_count(0)
        assert p.evaluate('plays')==0
    br.close()
