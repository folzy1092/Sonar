"""Z07. Длительная проверка реального HTMLAudioElement с локальным тестовым тоном, без ускорения часов."""
import base64
import io
import json
import math
import struct
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit
import os
import wave
from playwright.sync_api import sync_playwright

wav = io.BytesIO()
with wave.open(wav, 'wb') as track:
    track.setparams((1, 2, 8000, 0, 'NONE', ''))
    track.writeframes(b''.join(struct.pack('<h',int(1000*math.sin(2*math.pi*440*i/8000))) for i in range(8000))*24)

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
duration = int(sys.argv[2]) if len(sys.argv)>2 else 900
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page()
    page.set_default_timeout(12000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.goto(base + '/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media',timeout=60000)
    run=page.evaluate
    run("""async wav=>{
      const p=fixture.player
      const a=p.media
      // Снимаем заглушки интерфейсной фикстуры: настоящие play, pause, seek и события двух деков.
      for (const name of ['play','pause','seek','toggle']) delete p[name]
      p.tracks=[1,2].map(i=>({ref:'local:test'+i, title:'Тест', artist:'Sonar', artists:[], duration_ms:24000, available:true}))
      p.entryIds=[1,2]; p.pos=0; p.order=[0,1]; p.context='queue'
      fixture.settings.set('audio.crossfade',6)
      p.rateSource={el:a, ref:p.current.ref}
      window.seeks=0
      a.addEventListener('seeked',()=>++seeks)
      const blob=new Blob([Uint8Array.from(atob(wav),ch=>ch.charCodeAt(0))],{type:'audio/wav'})
      a.muted=true
      a.src=URL.createObjectURL(blob)
      await new Promise((resolve,reject)=>{
        a.addEventListener('canplay',resolve,{once:true})
        a.addEventListener('error',reject,{once:true})
        a.load()
      })
      window.p=p
      window.a=a
    }""",base64.b64encode(wav.getvalue()).decode())
    cdp=page.context.new_cdp_session(page)
    cdp.send('Performance.enable')
    samples=[]
    start=time.monotonic()
    cycle=0
    def sample():
        cdp.send('HeapProfiler.collectGarbage')
        metrics={r['name']:int(r['value']) for r in cdp.send('Performance.getMetrics')['metrics']
                 if r['name'] in ('JSHeapUsedSize','Nodes','Documents','JSEventListeners')}
        metrics.update(run('({seeks, position:a.currentTime,playing:p.playing,ref:p.current.ref})'))
        metrics.update(seconds=round(time.monotonic()-start,2),cycle=cycle)
        samples.append(metrics)
        print(metrics,flush=True)
        (out/'media.json').write_text(json.dumps(samples,indent=2))
    sample()
    while time.monotonic()-start < duration:
        rate=(.85,1,1.2)[cycle%3]
        lo=1000+(cycle%8)*2000
        before=run('seeks')
        assert run('([rate,lo])=>{a.playbackRate=rate;return p.startLyricLoop(lo,lo+3500)}',[rate,lo])
        page.wait_for_function('before=>seeks>=before+3',arg=before,timeout=24000)
        assert run('p.media===a && p.playing && p.pos===0 && !p.transitioning')
        if cycle%3==0:
            run('p.pause()')
            pos=run('a.currentTime')
            page.wait_for_timeout(320)
            assert abs(pos-run('a.currentTime'))<.08
        run('p.seek(500)')
        assert run('p.lyricLoop===null')
        assert not errors,errors[:3]
        cycle+=1
        if cycle%6==0:
            sample()
    run('p.pause()')
    sample()
    if len(samples)>4:
        stable=samples[2]
        assert samples[-1]['JSHeapUsedSize']-stable['JSHeapUsedSize'] < 8*1024*1024
        assert samples[-1]['JSEventListeners']-stable['JSEventListeners'] < 20
        assert samples[-1]['Nodes']-stable['Nodes'] < 250
    run('URL.revokeObjectURL(a.src)')
    browser.close()
