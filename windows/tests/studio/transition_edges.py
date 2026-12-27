"""TRIAL06, D07. Настоящие часы и выход плеера до конца файлов, без перемотки."""
import io
import json
import math
import os
import time
import wave
from array import array
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

base = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5274").rstrip("/")
assert urlsplit(base).hostname == "127.0.0.1"
folder = Path(os.environ["SONAR_EVIDENCE"])
folder.mkdir(parents=True, exist_ok=True)
lengths = [66, 3, 4, 66, 66, 64]


def local(route):
    url = route.request.url
    if not url.startswith(base + "/edges?"):
        return route.continue_() if url.startswith((base + "/", "blob:", "data:")) else route.abort()
    index = int(url.split("?")[-1])
    block = array("h", (int((420 if index == 0 else 6400) * math.sin(
        math.tau * (300 + index * 100) * i / 16000)) for i in range(16000)))
    result = io.BytesIO()
    with wave.open(result, 'wb') as f:
        f.setparams((1, 2, 16000, 0, 'NONE', ''))
        duration = lengths[index]
        if index == 3:
            f.writeframes(block.tobytes() * (duration - 12))
            f.writeframes(array('h', (round(v * (1 - i / 192000))
                                      for i, v in enumerate(block * 12))).tobytes())
        else:
            f.writeframes(block.tobytes() * duration)
    route.fulfill(status=200, content_type="audio/wav", body=result.getvalue())


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),
        args=['--mute-audio', '--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720})
    page.route("**/*", local)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(base + "/tests/studio/layers.html", wait_until='commit')
    page.wait_for_function('window.layers && window.fixture?.settings.loaded && fixture.player.media')
    run = page.evaluate
    run("""async lengths => {
      if (window.__TAURI_INTERNALS__) throw Error('fixture only')
      const {settings,api,player:p} = fixture
      await p.pendingQueueRestore
      window.p = p
      for (const name of ['play','pause','seek','toggle']) delete p[name]
      settings.verifiedProfileStamp = () => 'fixture'
      layers.account.checked = true
      layers.account.user = {username:'lab',subscription:{dev:true}}
      for (const [k,v] of Object.entries({'audio.blend':true,'audio.blend_type':'auto',
        'audio.blend_timing':'auto','audio.blend_length':10,'audio.crossfade':6,'audio.blend_debug':true,
        'general.similar_autoplay':false,'general.restore':'none'})) settings.mirror(k,v)
      const tracks = lengths.map((s,i)=>({ref:'sc:'+(i+1),title:'Тон '+(i+1),artist:'Тест',artists:[],
          duration_ms:s*1000,available:true,cover_url:null,album:null,url:null,explicit:false}))
      const index = ref => Number(ref.split(':')[1])-1
      function profile(ref) {
        const i = index(ref), seconds = lengths[i], n = Math.floor(seconds/2)
        const bars = Array.from({length:n},(_,j)=> i===0 ? .15 :
          i===3 ? Math.min(.6, .6*(n-j)/6) : .9)
        return {version:3,ref,durationMs:seconds*1000,startMs:0,endMs:seconds*1000,
          bpm:120,bpmConf:.97,beatMs:500,firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,
          loudness:-18,localLufs:Array(seconds).fill(-18),
          bars:{energy:bars,low:bars,mid:bars,onsets:bars,kicks:bars.map(()=>0x1111),highAttack:bars},
          phrases:[{bar:0,kind:'intro'},{bar:4,kind:'body'},{bar:n-5,kind:'outro'}].filter(x=>x.bar>=0&&x.bar<n)}
      }
      p.blendAnalysisOf = layers.blendAnalysis.peek = profile
      layers.blendAnalysis.request = async ref=>profile(ref)
      layers.blendAnalysis.cancel = ()=>{}
      const sources = new Map()
      api.streamUrl = async ref => {
        if (!sources.has(ref)) {
          const body = await fetch('/edges?'+index(ref))
          sources.set(ref, URL.createObjectURL(await body.blob()))
        }
        return {url:sources.get(ref),kind:'file',quality:'PCM',source:null,via:null}
      }
      api.trackSoundRefs = async()=>[]
      api.trackSound = async()=>null
      for (const k of ['mediaUpdate','savePlayerState','recordPlay','recentKeep','obsClock']) api[k]=async()=>{}
      await p.playList(tracks,0,'edge-fixture')
      p.analyser.smoothingTimeConstant = 0
      const data = new Float32Array(p.analyser.frequencyBinCount)
      window.read = () => {
        p.analyser.getFloatFrequencyData(data)
        const levels = lengths.map((_,i) => {
          const bin = Math.round((300+i*100)*p.analyser.fftSize/p.analyser.context.sampleRate)
          return Math.round(Math.max(...data.slice(bin-1,bin+2),-160))
        })
        const plans = p.blend.rankedPlans().map(x=>[x.kind,x.outMs,x.inMs,x.bars,x.score])
        return {pos:p.pos,ms:p.positionMs,ended:p.ended,playing:p.playing,phase:p.blend.phase,
          err:p.error,plans,levels,rank:document.querySelectorAll('.debug .parts').length}
      }
    }""", lengths)
    assert run('p.blendOn && p.playing && p.repeatMode==="off"'), run('[p.blendOn,p.playing,p.repeatMode,p.error]')
    start = time.monotonic()
    seen = set()
    audible = set()
    ranked = {}
    previous = -1
    with (folder / 'edges.jsonl').open('w') as log:
        while True:
            obs = run('read()')
            obs["elapsed"] = round(time.monotonic() - start, 3)
            print(json.dumps(obs), file=log, flush=True)
            n = obs['pos']
            assert not errors and not obs['err'] and n in (previous, previous+1), (errors, obs)
            assert obs["elapsed"] < sum(lengths)+12, obs
            if n != previous or obs['ended']:
                print(obs, flush=True)
            if obs['levels'][n] > -85:
                audible.add(n)
            if obs['phase'] == 'planned' and obs['rank'] == 3 and n not in ranked and len(obs['plans']) == 3:
                ranked[n] = obs['plans']
                page.locator('.debug').screenshot(path=folder/f'choices-{n}.png',timeout=3000)
                print("Dev", n, ranked[n], flush=True)
            if n in (1,2):
                # Первые кадры после смены записи ещё относятся к выходу предыдущей пары.
                assert obs['phase'] in ('idle', 'promoting', 'fallback'), obs
                if obs['plans']:
                    assert n == 1 and obs['phase'] == 'promoting' and obs['plans'] == ranked[0], obs
            seen.add(n)
            previous = n
            if obs['ended']:
                break
            page.wait_for_timeout(110)
    assert seen == audible == set(range(len(lengths))), (seen, audible)
    assert len(ranked) >= 2, ranked
    assert not errors, errors
    browser.close()
