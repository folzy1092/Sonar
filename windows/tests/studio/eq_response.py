"""Y01–03. Стереосигнал генерируется в браузере. Выход динамиков отключён."""
from pathlib import Path
import json
import os
import sys
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),
        args=['--mute-audio','--autoplay-policy=no-user-gesture-required'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda e:errors.append(e.stack))
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    page.goto(base + '/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    run = page.evaluate
    results = run("""async () => {
      studio.setup()
      const {eq}=listFixture
      const {matchedGains,attenuation}=await import('/src/player/eq-monitor.ts')
      const spectrum=[3,5,7,3,-4,8,4,2,-2,9,2,3]
      const checks=[]
      const rms=(buffer,lo=0)=>Math.sqrt(buffer.slice(lo).reduce((s,x)=>s+x*x,0)/(buffer.length-lo))
      eq.enabled=true
      eq.set(spectrum)
      for (const rate of [32000,44100,48000,96000]) {
        for (const ix of [0,51,105,155,202,249]) {
          const ctx=new OfflineAudioContext(2,Math.round(rate*.55),rate)
          const input=ctx.createGain()
          input.gain.value=0.04
          eq.connect(ctx,input,ctx.destination)
          const osc=ctx.createBufferSource()
          const freq=eq.response.hz[ix]
          const samples=ctx.createBuffer(1,ctx.length,rate)
          const dataIn=samples.getChannelData(0)
          for (let i=0;i<dataIn.length;++i) dataIn[i]=Math.sin(2*Math.PI*i*freq/rate)
          osc.buffer=samples
          osc.connect(input)
          osc.start()
          const data=await ctx.startRendering()
          const cycles=Math.round(.3*freq)
          const lo=data.length-Math.round(cycles*rate/freq)
          const measured=20*Math.log10(rms(data.getChannelData(0),lo)*Math.SQRT2/.04)
          const expected=eq.response.db[ix]
          if (eq.response.hz[255]>=rate/2) throw Error('Nyquist')
          checks.push({rate,freq,expected,measured,delta:Math.abs(measured-expected)})
        }
      }
      const ctx=new AudioContext({sampleRate:48000})
      const osc=ctx.createOscillator(), gain=ctx.createGain(), output=ctx.createAnalyser()
      osc.frequency.value=1000
      gain.gain.value=.03
      osc.connect(gain)
      output.fftSize=8192
      eq.connect(ctx,gain,output)
      const mute=ctx.createGain()
      mute.gain.value=0
      output.connect(mute).connect(ctx.destination)
      await ctx.resume()
      osc.start()
      const wait=ms=>new Promise(res=>setTimeout(res,ms))
      const sample=()=>{const wave=new Float32Array(8192);output.getFloatTimeDomainData(wave);return rms(wave)}
      await wait(300)
      const original=sample()
      await Promise.race([new Promise(resolve=>eq.monitor.read(resolve)),wait(4000).then(()=>{throw Error('meter')})])
      eq.monitor.select('dry')
      await wait(350)
      const dry=sample()
      for(let i=0;i<24;i++){eq.monitor.select(i%2?'dry':'wet');await wait(8)}
      eq.monitor.select('wet')
      await wait(350)
      const wet=sample()
      eq.monitor.end()
      await wait(350)
      const restored=sample()
      eq.updateHeadroom(true,false)
      await wait(220)
      const reduced=eq.monitor.wet.gain.value
      const expected=attenuation(eq.response.peak,true,false)
      eq.updateHeadroom(true,true)
      await wait(220)
      const normalized=eq.monitor.wet.gain.value
      if (matchedGains(0,1,1)!==null) throw Error('silence')
      window.eqFixture={ctx,eq,osc}
      return {checks,original,dry,wet,restored,expected,reduced,normalized}
    }""")
    (out/'measured.json').write_text(json.dumps(results,indent=2))
    delta=max(r['delta'] for r in results['checks'])
    print('Response',delta,'dB', {k:v for k,v in results.items() if k!='checks'})
    assert delta<0.2
    assert results['dry']>0.001 and abs(results['dry']/results['wet']-1)<0.025
    assert abs(results['restored']/results['original']-1)<0.02
    assert abs(results['reduced']-results['expected'])<0.002
    assert abs(results['normalized']-1)<0.001
    run("fixture.player.entryIds=fixture.player.tracks.map((_,i)=>100+i);fixture.player.playing=true")
    page.get_by_role('button',name='Эквалайзер',exact=True).first.click()
    eq=page.locator('[data-local-menu=eq]')
    eq.locator('svg[role=img]').first.wait_for()
    assert eq.get_by_role('slider').count()==12
    slider=eq.get_by_role('slider').nth(2)
    slider.focus()
    before=float(slider.get_attribute('aria-valuenow'))
    page.keyboard.press('ArrowDown')
    assert float(slider.get_attribute('aria-valuenow'))==before-0.5
    eq.get_by_role('button',name='Без эквалайзера').click()
    eq.get_by_role('button',name='Без эквалайзера',pressed=True).wait_for()
    page.screenshot(path=out/'eq.png',animations='disabled')
    eq.get_by_role('button',name='С эквалайзером').click()
    page.keyboard.press('Escape')
    run("eqFixture.osc.stop();eqFixture.ctx.close()")
    assert not errors,errors
    browser.close()
    print('Y01–03 OK')
