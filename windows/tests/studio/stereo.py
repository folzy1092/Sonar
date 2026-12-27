"""Y07–08. Два синтетических импульса, измерение буфера без вывода на динамики."""
from pathlib import Path
import json
import os
import sys
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),
        args=['--mute-audio', '--autoplay-policy=no-user-gesture-required'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(15000)
    errors = []
    page.on('pageerror', lambda e: errors.append(e.stack))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    page.add_init_script("""navigator.mediaDevices.enumerateDevices=async()=>[{kind:'audiooutput',deviceId:'synthetic',label:'Stereo'}]
      window.starts=0
      const original = AudioBufferSourceNode.prototype.start
      AudioBufferSourceNode.prototype.start = function(...args) {
        if(this.context instanceof AudioContext) window.starts++
        return original.apply(this,args)
      }""")
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    results = run("""async () => {
      studio.setup()
      const {stereoSource}=await import('/src/player/stereo-test.ts')
      const report=[]
      for (const sampleRate of [44100,48000]) {
        const frames=sampleRate*2
        const ctx=new OfflineAudioContext(2,frames,sampleRate)
        const output=stereoSource(ctx,1)
        const raw=output.source.buffer
        const rawLeft=raw.getChannelData(0), rawRight=raw.getChannelData(1)
        for(let i=0;i<sampleRate;i++) {
          if(rawLeft[i]!==rawRight[i+sampleRate] || rawRight[i]!==0 || rawLeft[i+sampleRate]!==0) throw Error("source")
        }
        output.source.start()
        const data=await ctx.startRendering()
        output.dispose()
        const l=data.getChannelData(0), r=data.getChannelData(1)
        let peak=0, channelDelta=0, leakagePeak=0, maxAbsError=0
        const delays=[], hz=[]
        for (const [side,c] of [l,r].entries()) {
          const start=sampleRate*(side+.25)
          const expected=k=>k>=0 && k<sampleRate/4 ? .035*Math.sin(440*2*Math.PI*k/sampleRate)*Math.sin(4*Math.PI*k/sampleRate)**2 : 0
          const edges=[]
          for(let i=0;i<frames;i++) {
            const k=i-start
            peak=Math.max(peak,Math.abs(c[i]))
            if(k<0 || k>=sampleRate/4) leakagePeak=Math.max(leakagePeak,Math.abs(c[i]))
            if(i<sampleRate)channelDelta=Math.max(channelDelta,Math.abs(l[i]-r[i+sampleRate]))
            maxAbsError=Math.max(maxAbsError,Math.abs(c[i]-expected(k)))
            if(k>sampleRate*.02 && k<sampleRate*.23 && c[i]>0 && c[i-1]<=0)
              edges.push(i-c[i]/(c[i]-c[i-1]))
          }
          delays.push(c.findIndex(v=>Math.abs(v)>1e-8)-start-Array.from({length:100},(_,i)=>expected(i)).findIndex(v=>Math.abs(v)>1e-8))
          hz.push(sampleRate*(edges.length-1)/(edges.at(-1)-edges[0]))
        }
        const [leftHz,rightHz]=hz, [leftDelayFrames,rightDelayFrames]=delays
        const frequencyErrorHz=Math.max(...hz.map(f=>Math.abs(f-440)))
        report.push({sampleRate,frames,peak,leftHz,rightHz,frequencyErrorHz,leftDelayFrames,rightDelayFrames,channelDelta,leakagePeak,maxAbsError})
      }
      return report
    }""")
    print(results)
    for row in results:
        assert row['leftDelayFrames'] == row['rightDelayFrames'] == 0
        # До рендера семплы совпадают точно. На выходе допускаем менее половины шага PCM16.
        assert row['leakagePeak'] == 0 and max(row['channelDelta'], row['maxAbsError']) < 1/65536
        assert abs(row['peak']-.035) < .0001 and row['frequencyErrorHz'] < .01
    (out/'stereo.json').write_text(json.dumps(results,indent=2)+'\n')
    run("listFixture.settingsPanel.show('player','audio')")
    row = page.locator('[data-stereo-test]:visible')
    button = row.locator('button')
    button.wait_for()
    state = "()=>[fixture.player.volume,fixture.player.media?.volume,fixture.player.media?.muted,fixture.player.positionMs]"
    before = run(state)
    print('Initial', before, row.inner_text(), run("!!fixture.player.previewBus"))
    assert run("starts") == 0
    button.focus()
    page.keyboard.press('Enter')
    page.wait_for_function("starts === 1")
    page.get_by_text("Правый канал", exact=True).wait_for()
    page.get_by_text("Проверить", exact=True).and_(button).wait_for()
    assert run(state) == before
    button.click()
    page.wait_for_function("starts === 2")
    run('fixture.player.media.muted=true')
    page.wait_for_function("document.querySelector('[data-stereo-test] button').disabled")
    assert run("fixture.player.media.muted") and run("starts") == 2
    run('fixture.player.media.muted=false')
    button.click()
    page.wait_for_function("starts === 3")
    run('fixture.player.playing=true')
    page.wait_for_function("document.querySelector('[data-stereo-test] button').disabled")
    run('fixture.player.playing=false')
    button.click()
    page.wait_for_function("starts === 4")
    button.click()
    assert run(state) == before and run("starts") == 4
    assert not errors, errors
    browser.close()
    print('PASS stereo. Explicit start, mute, playback, stop, preservation of volume and position.')
