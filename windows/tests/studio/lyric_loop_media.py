"""L05. Реальный дек и его события в браузере. Локальный WAV с тишиной."""
import base64
import io
import os
import wave
from playwright.sync_api import sync_playwright

wav = io.BytesIO()
with wave.open(wav, 'wb') as track:
    track.setparams((1, 2, 8000, 0, 'NONE', ''))
    track.writeframes(bytes(2 * 8000 * 24))

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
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
      window.seeks=[]
      a.addEventListener('seeked',()=>seeks.push(a.currentTime))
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
    for rate in (0.7,1.3):
        assert run('rate => {a.playbackRate=rate; seeks.length=0; return p.startLyricLoop(22700,23100)}',rate)
        page.wait_for_function('seeks.length>=3')
        assert run('p.playing && p.pos===0 && p.media===a && !p.transitioning')
        assert run('seeks.every(s=>Math.abs(s-22.7)<0.10)'), run('seeks')
        run('p.pause()')
        pos=run('a.currentTime')
        page.wait_for_timeout(350)
        assert abs(pos-run('a.currentTime'))<0.05
        print('rate',rate,run('seeks'))
    # Конец WAV: pause, timeupdate и ended могут приходить в разной очередности.
    assert run('seeks.length=0; p.startLyricLoop(23500,24000)')
    page.wait_for_function('seeks.length>=3')
    assert run('p.playing && p.pos===0 && !p.transitioning && seeks.every(s=>Math.abs(s-23.5)<0.10)'),run('seeks')
    run('p.seek(1000)')
    assert run('p.lyricLoop===null')
    run('p.pause(); URL.revokeObjectURL(a.src)')
    assert not errors, errors
    browser.close()
print('L05 HTMLAudioElement OK')
