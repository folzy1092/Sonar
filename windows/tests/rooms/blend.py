"""R6. Изолированная страница комнаты и звук двух деков, только локальные тестовые тоны."""
from array import array
import io
import math
import os
import wave
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

base = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5271").rstrip("/")
assert urlsplit(base).hostname == "127.0.0.1"


def route_local(route):
    url = route.request.url
    if url.startswith(base + "/tone?"):
        hz = 400 if url.endswith("1") else 700
        block = array("h", (int(1600 * math.sin(math.tau * hz * i / 16000)) for i in range(16000)))
        buf = io.BytesIO()
        with wave.open(buf, "wb") as f:
            f.setparams((1, 2, 16000, 0, "NONE", ""))
            f.writeframes(block.tobytes() * 20)
        return route.fulfill(status=200, content_type="audio/wav", body=buf.getvalue())
    if url.startswith((base + "/", "blob:", "data:")):
        return route.continue_()
    route.abort()


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),
                                 args=["--mute-audio", "--autoplay-policy=no-user-gesture-required"])
    errors = []
    for width, lang in [(1280, "ru"), (375, "de"), (720, "en"), (1240, "uk"), (1340, "es"), (1920, "pl")]:
        page = browser.new_page(viewport={"width": width, "height": 800}, reduced_motion="reduce")
        page.route("**/*", route_local)
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.goto(base + "/tests/rooms/preview.html?controls&lang=" + lang, wait_until="domcontentloaded")
        page.wait_for_function("!!window.fixture")
        run = page.evaluate
        run("""async () => {
            const {account} = await import('/src/lib/account.svelte.ts')
            window.access = deep => { account.user = {username:'me',subscription:{deep}} }
            access(false)
            const live = fixture.roomLive
            live.blendProtocol = true
            window.joined = live.confirmed.members.map(m=>({...m,queue_editor:false}))
            snapshot({host:'me',leader:'me',speed:1,members:joined})
        }""")
        group = page.locator(".room-mix")
        buttons = group.get_by_role("button")
        expect(buttons.first).to_be_disabled()
        run("access(true)")
        expect(buttons.first).to_be_enabled()
        buttons.first.press("Enter")
        offer = run("fixture.commands.at(-1).op")
        assert offer["type"] == "blend.offer" and offer["a"] == "q0" and offer["b"] == "q1"
        run("""() => {
            window.reply = (ready,stage='preparing') => snapshot({blend:{...fixture.commands[0].op,id:'b5',ready,stage}})
            reply(['me'])
        }""")
        expect(buttons).to_have_count(2)
        expect(buttons.first).to_be_disabled()
        run("reply(['me','other'])")
        expect(buttons.first).to_be_enabled()
        buttons.first.press("Space")
        assert run("fixture.commands.at(-1).op") == {"type": "blend.start", "id": "b5"}
        run("reply([],'unavailable')")
        expect(buttons).to_have_count(1)
        expect(group.get_by_role("status")).to_be_visible()
        buttons.first.press("Enter")
        assert run("fixture.commands.at(-1).op") == {"type": "blend.cancel", "id": "b5"}
        run("snapshot({host:'other',leader:'other'})")
        expect(buttons).to_have_count(0)
        assert run('document.querySelector("#screen").scrollWidth <= innerWidth+1'), lang
        assert not errors, errors
        print("UI", lang, width, flush=True)
        page.close()
    pages = []
    for participant in ('host', 'guest'):
        page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce")
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.route("**/*", route_local)
        page.goto(base + "/tests/studio/layers.html", wait_until="commit")
        page.wait_for_function("window.layers && window.fixture?.settings.loaded && fixture.player.media")
        run = page.evaluate
        run("""async () => {
            if (window.__TAURI_INTERNALS__) throw Error('fixture only')
            const {RoomPlayback} = await import('/src/lib/rooms/room-playback.svelte.ts')
            const {settings,api,player:p} = fixture
            await p.pendingQueueRestore
            for (const name of ['play','pause','seek','toggle']) delete p[name]
            settings.verifiedProfileStamp = () => 'fixture'
            settings.mirror('audio.crossfade', 6)
            settings.mirror('audio.blend', true)
            layers.account.checked = true
            const tracks = [1,2].map(i => ({ref:'sc:'+i, title:'Tone '+i, artist:'Test', artists:[],
              duration_ms:20000,available:true,cover_url:null,album:null,url:null,explicit:false}))
            window.opens = []
            api.streamUrl = async ref => {
              opens.push(ref)
              const response = await fetch('/tone?'+ref)
              return {url:URL.createObjectURL(await response.blob()),kind:'file',quality:'PCM',source:null,via:null}
            }
            api.trackSoundRefs = async()=>[]
            api.trackSound = async()=>null
            for (const k of ['mediaUpdate','savePlayerState','recordPlay','recentKeep','obsClock']) api[k]=async()=>{}
            window.p = p
            window.acks = []
            window.sync = new RoomPlayback({resolve:async ref=>tracks.find(t=>t.ref===ref),
              serverNow:Date.now,blendReady:(room,ready)=>acks.push(ready)})
            window.room = {id:'lab',host:'host',leader:'host',members:[],djs:[],rev:1,pos:0,speed:1,
              closed:false,playing:true,anchor:{server_ts_ms:Date.now(),position_ms:8000},
              queue:tracks.map((t,i)=>({ref:t.ref,entry_id:'q'+i,added_by:'host'}))}
            window.update = patch => { room={...room,...patch,rev:room.rev+1}; sync.follow(room) }
            window.plan = {a:'q0',b:'q1',a_end_ms:20000,b_end_ms:20000,b_in_ms:0,a_out_ms:14000,
              duration_ms:6000,start_ms:null,version:1,stage:'preparing',ready:[],id:'b4',rates:[1,1],
              gains:Array.from({length:33},(_,i)=>[+Math.cos(Math.PI*i/64).toFixed(7),+Math.sin(Math.PI*i/64).toFixed(7)])}
            sync.follow(room)
        }""")
        page.wait_for_function("p.playing && p.context==='room:lab' && !p.loading")
        run("update({blend:plan})")
        page.wait_for_function("acks.length>0", timeout=12000)
        assert run("acks[0]"), run("({opens,ctx:p.context,err:p.error,deck:p.decks.map(d=>[d.readyState,d.duration])})")
        run("""() => {
            window.a=p.media
            window.b=p.decks.find(d=>d!==a)
            window.at = () => p.decks.map(d=>[d.currentTime,d.paused,p.chains.get(d).gain.gain.value])
            const meter = p.analyser
            meter.fftSize = 4096
            meter.smoothingTimeConstant = 0
            window.levels = () => {
                const octaves = new Float32Array(meter.frequencyBinCount)
                meter.getFloatFrequencyData(octaves)
                return [400,700].map(hz => {
                    const i = Math.round(hz * meter.fftSize / meter.context.sampleRate)
                    return Math.round(Math.max(...octaves.slice(i-1,i+2), -150))
                })
            }
        }""")
        pages.append(page)
        page.wait_for_function("levels()[0]>-80 && levels()[1]<-85")
    def play(position, delay=0):
        now = pages[0].evaluate("Date.now()")
        for index, page in enumerate(pages):
            if index and delay:
                page.wait_for_timeout(delay)
            page.evaluate("""([now,pos]) => update({
              playing:true,anchor:{server_ts_ms:now,position_ms:pos},
              blend:{...plan,stage:'armed',start_ms:now+14000-pos}
            })""", [now, position])

    play(16500, 165)
    for page in pages:
        page.wait_for_function("!b.paused && b.currentTime>2.5 && at().every(v=>v[2]>.2 && v[2]<.95)")
        page.wait_for_function("levels().every(v=>v>-80)", timeout=2500)
        print("during", page.evaluate("at()"), "dB", page.evaluate("levels()"), flush=True)
    phases = [page.evaluate("Date.now()-b.currentTime*1000") for page in pages]
    delta = abs(phases[0]-phases[1])
    print("B drift ms", round(delta, 2), flush=True)
    assert delta < 180, phases
    for page in pages:
        page.evaluate("""update({playing:false,anchor:{server_ts_ms:Date.now(),position_ms:17000},
            blend:{...plan,stage:'armed',start_ms:null}})""")
    for page in pages:
        page.wait_for_function("a.paused && b.paused && levels().every(v=>v<-95)", timeout=2000)
    play(17000)
    for page in pages:
        page.wait_for_function("!b.paused && b.currentTime>=6.1", timeout=7500)
    now = pages[0].evaluate('Date.now()')
    for page in pages:
        page.evaluate("now => update({pos:1,blend:undefined,anchor:{server_ts_ms:now,position_ms:6100}})", now)
    for page in pages:
        run = page.evaluate
        page.wait_for_function("levels()[0]<-85 && levels()[1]>-80", timeout=2500)
        assert run("p.media===b && p.current.ref==='sc:2' && !b.paused && a.paused"), run("({opens,at:at()})")
        assert run("opens") == ["sc:1", "sc:2"]
        print("promoted", run("at()"), "dB", run("levels()"), flush=True)
        run("sync.stop()")
    assert not errors, errors
    browser.close()
