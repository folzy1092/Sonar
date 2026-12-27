"""WIN-A03. Настоящие Главная и плеер, разные локальные WAV с тишиной для каждой записи."""
import base64
from io import BytesIO
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
import wave
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
wav = BytesIO()
with wave.open(wav, 'wb') as stream:
    stream.setparams((1, 2, 8000, 0, 'NONE', ''))
    stream.writeframes(bytes(2 * 8000 * 75))


def check(page, mode):
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    run = page.evaluate
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media', timeout=90000)
    run("""([mode,wav])=>{
      const {api,player:p,settings:s}=fixture, {homeServer:h,account:a,offline,router}=listFixture
      for (const key of ['play','pause','seek','toggle']) delete p[key]
      studio.updater.auto=async()=>{}
      studio.empty()
      a.checked=true
      a.signedIn=true
      a.user={id:'home',username:'home',display_name:'Дом'}
      s.set('appearance.mode',mode)
      s.set('appearance.animations',false)
      s.set('general.similar_autoplay',false)
      s.set('audio.mse',false)
      s.set('audio.blend',false)
      const rows=Array.from({length:26},(_,i)=>({ref:'sc:'+(501+i),title:'Запись '+(i+1),artist:'Исполнитель '+(i+1),
          artists:[],duration_ms:75000,album:null,url:null,cover_url:null,available:true,explicit:false}))
      const blob=new Blob([Uint8Array.from(atob(wav),ch=>ch.charCodeAt(0))],{type:'audio/wav'})
      const urls=new Map(rows.map(t=>[t.ref,URL.createObjectURL(blob)]))
      const refs=rows.slice(0,3).map(t=>t.ref)
      Object.assign(window,{p,rows,offline,h,urls,hits:[],waveCalls:0,ready:false})
      api.wavePortion=async()=>{waveCalls++;return ready?rows.slice(3,6):[]}
      api.cachedTracks=async()=>rows.slice(0,3)
      api.streamUrl=async ref=>{
        hits.push(ref)
        return {kind:'file',url:urls.get(ref),quality:'wav',via:null,source:null}
      }
      api.localTracks=api.preferredTwins=api.favorites=api.recentTracks=async()=>[]
      api.offlineTracks=async()=>rows.slice(6)
      api.offlineMixSignals=async()=>({tracks:[],recent_tags:[]})
      api.trackSound=async()=>null
      api.cacheTracks=api.mediaUpdate=api.recentKeep=async()=>{}
      h.elsewhere={device:{name:'Мобильный',platform:mode==='dark'?'ios':'android'},updated_at:Date.now(),
        state:{track:rows[1],ref:refs[1],queue:refs,queue_index:1,position_ms:15000}}
      window.playing=()=>p.playing&&!p.media.paused&&p.media.currentSrc===urls.get(p.current?.ref)
      router.go('home')
    }""", [mode, base64.b64encode(wav.getvalue()).decode()])
    resume = page.locator('[data-local-menu="handoff"] .resume-main')
    listen = page.locator('.hero .listen')
    expect(resume).to_have_accessible_name('Продолжить с ' + ('iPhone' if mode == 'dark' else 'Android'))
    expect(resume).to_contain_text('Запись 2')
    assert run('!p.playing && !hits.length')
    page.screenshot(path=out/f'{mode}-home.png')
    resume.press('Enter')
    page.wait_for_function("playing() && p.current.ref==='sc:502' && p.media.currentTime>=14.9")
    assert run("p.media.currentTime<18 && p.pos===1 && p.tracks.map(t=>t.ref).join()==='sc:501,sc:502,sc:503'")
    expect(resume).to_have_count(0)
    expect(page.locator('.pins h2')).to_be_focused()
    run("p.pause()")
    listen.click()
    page.get_by_text('Sonar Mix пока нечего предложить', exact=True).first.wait_for()
    assert run("!p.playing && p.current.ref==='sc:502' && p.pos===1 && !studio.wave.active")
    page.screenshot(path=out/f'{mode}-empty.png')
    run('ready=true')
    listen.click()
    page.wait_for_function("playing() && p.context==='wave' && p.current.ref==='sc:504'")
    expect(listen).to_contain_text('Пауза')
    listen.click()
    page.wait_for_function('p.media.paused')
    run('offline.refs=new Set(rows.slice(6).map(t=>t.ref));offline.on=true')
    local = page.get_by_role('button',name='Sonar Mix офлайн',exact=True)
    local.wait_for()
    expect(resume).to_have_count(0)
    expect(listen).to_have_count(0)
    requests = run("waveCalls")
    local.click()
    page.wait_for_function("playing() && p.context==='offline'")
    assert run("p.tracks.length>0 && p.tracks.every(t=>offline.refs.has(t.ref)) && offline.refs.has(p.current.ref)")
    assert run("waveCalls")==requests and not errors, errors
    page.screenshot(path=out/f'{mode}-offline.png')
    print(mode, 'PASS signed handoff, empty, Mix, offline', run('[p.current.ref,p.media.currentSrc===urls.get(p.current.ref),p.tracks.length]'))


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    for mode in ('dark', 'light'):
        page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
        page.set_default_timeout(12000)
        try:
            check(page, mode)
        except Exception:
            page.screenshot(path=out/f'{mode}-failure.png')
            print(page.evaluate('[p.current?.ref,p.playing,p.context,p.error,hits,waveCalls,document.activeElement?.tagName]'))
            raise
        finally:
            page.close()
    browser.close()
