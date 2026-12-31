"""Real SocialPage/RoomView: visible room metadata is separate from playable tracks."""
import os
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5271').rstrip('/')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base + '/tests/rooms/preview.html?lang=ru&controls')
    page.wait_for_function('!!window.fixture')
    page.evaluate("""async () => {
      const {api}=await import('/src/lib/api.ts')
      const r=fixture.roomLive
      const refs=Array.from({length:40},(_,i)=>'yt:fixture_'+String(i).padStart(3,'0'))
      window.displayCalls=[]
      api.cachedTracks=async()=>[]
      api.fillTracks=async()=>({tracks:[],failed:[]})
      api.roomTrackDisplay=async wanted=>{
        displayCalls.push([...wanted])
        return wanted.map(ref=>({ref,title:'Room catalog '+refs.indexOf(ref),artist:'Synthetic artist',
          duration_ms:123000,cover_url:null}))
      }
      window.displayRefs=refs
      r.tracks=new Map()
      snapshot({queue:refs.map((ref,i)=>({ref,entry_id:'d'+i,added_by:'other'})),pos:0})
    }""")
    page.wait_for_function("document.querySelector('.now .title')?.textContent==='Room catalog 0'")
    assert page.evaluate('displayCalls.flat().includes(displayRefs[0]) && displayCalls.flat().includes(displayRefs[1])')
    assert not page.evaluate('displayCalls.flat().includes(displayRefs[30])'), page.evaluate('displayCalls')
    row = page.locator('.queue ol li').nth(30)
    assert 'yt:' not in row.inner_text()
    row.scroll_into_view_if_needed()
    page.wait_for_function("document.querySelectorAll('.queue ol li')[30]?.textContent.includes('Room catalog 30')")
    assert page.evaluate('displayCalls.flat().includes(displayRefs[30])')
    assert page.evaluate('displayCalls.every(batch=>batch.length<=12)')
    assert page.evaluate('new Set(displayCalls.flat()).size===displayCalls.flat().length')
    assert page.evaluate('fixture.roomLive.displayTracks.has(displayRefs[30]) && !fixture.roomLive.tracks.has(displayRefs[30])')
    assert page.evaluate('fixture.commands.length===0')
    assert not errors, errors
    browser.close()
print('Room visible metadata and playback separation OK')
