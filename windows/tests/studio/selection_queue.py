"""TRIAL12. Синтетический большой список и настоящий перенос мышью без сети и звука."""
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.set_default_timeout(8000)
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""() => {
        studio.setup()
        fixture.lyrics.close()
        const {api,router}=listFixture
        const p = fixture.player
        p.entryIds=p.tracks.map((_,i)=>i+1)
        p.lastEntryId=40
        p.saveState=()=>{}
        const tracks=Array.from({length:10000}, (_,i)=>{
          const k=i/20
          const rank=({78:74,80:74,74:78,75:80})[k]??k
          return {...p.tracks[2],item_id:'i'+i,ref:'sc:'+(k===80?1560:i),cover_url:null,added_at:100000-i,
            title:'Трек '+String(rank).padStart(5,'0'),artist:Number.isInteger(k)?'Берег':'Лес',available:true}
        })
        const list={id:'pl_big',name:'Большой список',tracks,track_count:tracks.length,hidden:false,
          duration_ms:600000,owner:null,collaborators:[],covers:[]}
        api.playlist=async()=>list
        api.playlists=async()=>[{...list,tracks:null}]
        api.cacheTracks=async()=>{}
        router.go('playlist',list.id)
    }""")
    tracks = page.locator('#tracks')
    row = lambda n: tracks.locator(f'[data-item-id="i{n*20}"]')
    row(0).wait_for()
    page.locator('.shell .find input:visible').first.fill('Берег')
    tracks.locator('[data-item-id="i1"]').wait_for(state='detached')
    page.locator('button[aria-label="Выбрать треки"]:visible').first.click()
    row(58).scroll_into_view_if_needed()
    row(80).wait_for()
    row(80).evaluate("x => x.scrollIntoView({block:'center'})")
    row(78).press('Enter')
    row(80).press('Enter')
    expect(tracks.locator('.selected')).to_have_count(2)
    scroll = tracks.evaluate('x=>x.scrollTop')
    assert scroll > 0
    sort = page.locator('.sel button[aria-label^="Сортировка"]')
    sort.press('Enter')
    expect(sort).to_be_focused()
    assert tracks.evaluate('x=>x.scrollTop') == scroll
    row(81).press('Shift+Enter')
    expected = ['i'+str(i*20) for i in (78, 80, 76, 77, 74, 79, 75, 81)]
    selected = lambda: tracks.locator('.selected').evaluate_all('rows=>rows.map(r=>r.dataset.itemId)')
    assert selected() == expected, selected()
    target = page.locator('.sel button[aria-label="В очередь"]')
    source = row(79)
    source.scroll_into_view_if_needed()
    scroll = tracks.evaluate('x=>x.scrollTop')
    source.hover()
    page.mouse.down()
    box = target.bounding_box()
    page.mouse.move(box['x']+box['width']/2, box['y']+box['height']/2, steps=12)
    expect(target).to_have_class('tool plain on')
    page.mouse.up()
    undo = page.locator('.toast .act:visible').first
    undo.wait_for()
    queued = run('fixture.player.order.slice(40).map(i=>fixture.player.tracks[i].item_id)')
    assert queued == expected, queued
    assert tracks.evaluate('x=>x.scrollTop') == scroll
    expect(source).to_be_focused()
    page.screenshot(path=out/'selected.png')
    undo.press('Enter')
    expect(source).to_be_focused()
    assert selected() == expected
    assert tracks.evaluate('x=>x.scrollTop') == scroll
    assert run('fixture.player.order.every((i,j)=>i===j) && fixture.player.tracks.length===40 && fixture.player.pos===0')
    # Тот же путь с клавиатуры. Отмена не должна затрагивать более позднюю вставку.
    target.press('Enter')
    run("fixture.player.addToQueue([{...fixture.player.tracks[1],ref:'sc:1560',item_id:'later'}],false)")
    undo.press('Enter')
    expect(target).to_be_focused()
    assert run('fixture.player.tracks.length===41 && fixture.player.tracks.at(-1).item_id==="later"')
    # Смена области во время жеста не должна отправить старое выделение.
    source.hover()
    page.mouse.down()
    page.mouse.move(box['x']+box['width']/2, box['y']+box['height']/2, steps=12)
    run('listFixture.invalidateImportScope()')
    page.mouse.up()
    assert run('fixture.player.tracks.length===41')
    assert not errors, errors
    print('TRIAL12: 10000 → 500 → 8, два вхождения, Shift, мышь, клавиатура, фокус, прокрутка, отмена')
    browser.close()
