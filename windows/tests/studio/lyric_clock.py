"""Lyrics must follow the guarded transport timeline, never a reused decoder's old clock."""
import os
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media', timeout=60000)
    run = page.evaluate
    run("""() => {
      studio.setup()
      const {player:p, lyrics:l, api}=fixture
      const a=p.media
      const rows=tag=>({source:'sonar',isSynced:true,lines:Array.from({length:40},(_,i)=>({
        time:i*3,duration:3,text:tag+' '+i,isBackground:false
      }))})
      let release
      api.lyrics=track=>track.ref==='sc:91002'
        ? new Promise(resolve=>{release=()=>resolve({lyrics:rows('B'),revision:1})})
        : Promise.resolve({lyrics:rows('A'),revision:1})
      api.lyricsOffset=async()=>0
      p.tracks=['sc:91001','sc:91002','sc:91002'].map((ref,i)=>({
        ref,title:'Fixture '+i,artist:'Synthetic',artists:[],duration_ms:120000,available:true
      }))
      p.entryIds=[91001,91002,91003];p.order=[0,1,2];p.pos=0;p.durationMs=120000
      Object.defineProperties(a,{
        currentTime:{value:112,writable:true,configurable:true},
        duration:{value:120,writable:true,configurable:true},
        readyState:{value:4,writable:true,configurable:true},
        src:{value:'synthetic-fixture',configurable:true}
      })
      p.rateSource={el:a,ref:p.current.ref}
      p.place(112000)
      l.view='both';l.offset=0;l.open()
      window.timelineFixture={p,l,a,rows,release:()=>release?.()}
    }""")
    full = page.locator('.fs .lyrics')
    def active(i):
        page.wait_for_function("i=>document.querySelector('.fs .lyrics .active[data-line]')?.dataset.line===String(i)", arg=i)
        assert full.locator(f'.active[data-line="{i}"]').count() == 1
    def settle():
        run('() => new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done())))')
    page.wait_for_function("fixture.lyrics.ref==='sc:91001' && fixture.lyrics.status==='ready'")
    active(37)
    # A's reused native element still reports its old end while B's transport has placed 3s.
    run("""() => {
      const {p,a}=timelineFixture
      p.rateSource=null;p.pos=1;p.place(3000)
      a.dispatchEvent(new Event('timeupdate'))
    }""")
    page.wait_for_function("fixture.lyrics.ref==='sc:91002' && fixture.lyrics.status==='loading'")
    run('timelineFixture.release()')
    page.wait_for_function("fixture.lyrics.ref==='sc:91002' && fixture.lyrics.status==='ready'")
    settle()
    assert abs(run('fixture.player.frameMs()')-3000)<1
    # Red before the fix: the independent clock highlights B row 37, not row 1.
    observed = full.locator(".active[data-line]").get_attribute("data-line")
    assert observed == "1", (observed, run("fixture.player.frameMs()"))
    active(1)
    assert full.locator('.active[data-line="1"]').inner_text().strip() == 'B 1'
    # Same reference, different queue occurrence, no lyric response/data replacement.
    run("""() => {
      const {p,a}=timelineFixture
      p.rateSource={el:a,ref:p.current.ref};a.currentTime=112
      p.place(112000);a.dispatchEvent(new Event('seeked'))
    }""")
    active(37)
    # A note held open on the old occurrence must not pin the next occurrence's scroll.
    run("fixture.lyrics.notes = new Map([[37, {body: 'Synthetic note'}]])")
    full.locator('[data-line="37"]').hover()
    full.locator('.note.open').wait_for()
    run("""() => {
      const {p,a}=timelineFixture
      p.rateSource=null;p.pos=2;p.place(0)
      a.dispatchEvent(new Event('timeupdate'))
    }""")
    active(0)
    assert full.locator('.note.open').count() == 0
    # A restored HLS seek owns the intended time even while native metadata is unavailable.
    run("""() => {
      const {p,a}=timelineFixture
      p.place(9000);p.rateSource={el:a,ref:p.current.ref}
      a.readyState=0;a.currentTime=0;a.dispatchEvent(new Event('timeupdate'))
    }""")
    active(3)
    # Real explicit backwards seek and user offset still act on the same timeline.
    run("""() => {
      const {p,a,l}=timelineFixture
      a.readyState=4;a.currentTime=3
      for(const event of ['seeking','seeked','timeupdate']) a.dispatchEvent(new Event(event))
      l.offset=3
    }""")
    active(2)
    run('fixture.lyrics.offset=0')
    active(1)
    # A different (promoted) deck owns the transport; the outgoing deck's late event is ignored.
    run("""() => {
      const {p,a}=timelineFixture
      const b=p.decks.find(deck=>deck!==a)
      Object.defineProperties(b,{currentTime:{value:60,writable:true,configurable:true},
        duration:{value:120,configurable:true},readyState:{value:4,configurable:true}})
      p.audio=b;p.rateSource={el:b,ref:p.current.ref};p.place(60000)
      a.currentTime=112;a.dispatchEvent(new Event('timeupdate'))
    }""")
    active(20)
    viewport = full.locator('.scroller').bounding_box()
    active_row = full.locator('.active[data-line="20"]').bounding_box()
    assert viewport['y'] <= active_row['y'] < viewport['y'] + viewport['height'], (viewport, active_row)
    assert not errors, errors
    browser.close()
print('Lyrics transport ownership and offset OK')
