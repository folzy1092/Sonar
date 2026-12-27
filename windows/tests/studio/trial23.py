"""TRIAL23. Смена источника при потере сети, поздний ответ, ручная пауза и перемотка на ПК."""
import os
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274").rstrip("/")
assert urlsplit(base).hostname == "127.0.0.1"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),
        args=["--mute-audio", "--autoplay-policy=no-user-gesture-required", "--disable-background-networking"])
    errors, external = [], []
    for mode in ("late", "expired", "paused", "seek", "reselect"):
        page = browser.new_page(service_workers="block")
        page.set_default_timeout(15000)
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base + "/", "data:", "blob:"))
                   else (external.append(urlsplit(r.request.url).hostname), r.abort()))
        page.goto(base + "/tests/studio/layers.html", wait_until="commit")
        page.wait_for_function("window.layers && window.fixture?.settings.loaded && fixture.player.media", timeout=90000)
        page.evaluate("""async mode => {
          const {player:p, api, settings} = fixture
          const {offline} = await import('/src/lib/offline.svelte.ts')
          await p.pendingQueueRestore
          for (const name of ['play','pause','seek','toggle']) delete p[name]
          for (const name of ['mediaUpdate','savePlayerState','recordPlay','recentKeep','obsClock','cacheTracks'])
            api[name] = async () => {}
          api.trackSoundRefs = api.localChoices = api.localTracks = async () => []
          api.trackSound = async () => null
          settings.mirror('audio.blend',false)
          settings.mirror('audio.crossfade',0)
          const track = {ref:'sc:42', title:'Проверка',artist:'Studio',artists:[], duration_ms:30000,available:true,
            album:null, cover_url:null, url:null, explicit:false}
          // Два локальных адреса одного синтетического WAV. Сетевые сервисы не вызываются.
          function wav() {
            const size = 8000 * 30 * 2
            const data = new Uint8Array(44 + size)
            const view = new DataView(data.buffer)
            for (const [i,s] of [[0,'RIFF'],[8,'WAVEfmt '],[36,'data']]) data.set(new TextEncoder().encode(s),i)
            for (const [i,n] of [[4,size+36],[16,16],[24,8000],[28,16000],[40,size]]) view.setUint32(i,n,true)
            for (const [i,n] of [[20,1],[22,1],[32,2],[34,16]]) view.setUint16(i,n,true)
            return URL.createObjectURL(new Blob([data],{type:'audio/wav'}))
          }
          const old = wav(), local = wav()
          const state = {count:0,starts:0}
          const stream = cached => ({url:cached ? local : old,kind:'file',via:null,source:null,
            signal:{cached,service:cached?'ym':'sc',container:'wav'},quality:cached?'local':'old'})
          api.streamUrl = async () => {
            if (++state.count === 2) return new Promise((done,fail) => {
              state.finish = () => mode === 'expired' ? fail(new Error('410')) : done(stream(false))
            })
            return stream(offline.on || (mode === 'reselect' && state.count > 2))
          }
          await p.playList([track],0,'selection')
          const media = p.media
          media.addEventListener('play', () => state.starts++)
          Object.assign(window, {p,media,state,local,offline,change() {
            state.delayed = p.sourceChanged(track.ref)
            if (mode === 'reselect') {
              p.seek(24500)
              p.pause()
              state.reselect = p.sourceChanged(track.ref)
              return
            }
            if (mode === 'paused') p.pause()
            if (mode === 'seek') p.seek(24500)
            offline.refs = new Set([track.ref])
            offline.apply(true)
          }})
        }""", mode)
        page.wait_for_function("p.playing && media.currentTime > 0.35 && p.positionMs > 150")
        page.evaluate("change()")
        page.wait_for_function("state.count === 3 && media.src === local && media.readyState >= 2")
        page.evaluate("async () => {state.finish(); await Promise.all([state.delayed,state.reselect])}")
        paused = mode in ("paused", "reselect")
        if not paused:
            page.wait_for_function("!media.paused && media.currentTime > 0.4")
        result = page.evaluate("""() => ({current:p.current.ref, ms:media.currentTime*1000, paused:media.paused,
          calls:state.count, starts:state.starts, error:p.error, local:media.src===local, quality:p.quality})""")
        print(mode, result, flush=True)
        assert not errors and not external, (errors, external)
        assert result["local"] and result["quality"] == "local" and result["current"] == "sc:42" and not result["error"]
        assert result["ms"] >= 140
        assert result["calls"] == 3 and result["paused"] == paused and result["starts"] == int(not paused)
        if mode in ("seek", "reselect"):
            assert 24490 <= result["ms"] < 29000
        page.close()
    browser.close()
