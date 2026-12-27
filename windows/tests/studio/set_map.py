"""G08. Реальный приём B, повтор двух синтетических сигналов и смена профиля."""
import io
import math
import os
import sys
import wave
from array import array
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
calls, errors = [], []

def signal(hz):
    block = array('h',(int(4000*math.sin(math.tau*hz*i/16000)) for i in range(16000)))
    buf=io.BytesIO()
    with wave.open(buf,'wb') as f:
        f.setparams((1,2,16000,0,'NONE',''))
        f.writeframes(block.tobytes()*60)
    return buf.getvalue()

sources = {'local:1':signal(103), 'sc:2':signal(617)}
def respond(route):
    url=route.request.url
    if url.startswith((base+'/file?',base+'/preview?')):
        ref=parse_qs(urlsplit(url).query)['ref'][0]
        calls.append(ref)
        if ref not in sources:
            return route.fulfill(status=404,body=b'')
        return route.fulfill(status=200,content_type='audio/wav',body=sources[ref])
    if url.startswith((base+'/','blob:','data:')):
        return route.continue_()
    route.abort()

with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ['SONAR_CHROMIUM'],args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.set_default_timeout(12000)
    page.route('**/*',respond)
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    dialog=page.get_by_role('dialog',name='Переходы сета')
    button=lambda name:dialog.get_by_role('button',name=name,exact=True).first
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        run("""() => {
          studio.setup()
          layers.account.checked=true
          fixture.settings.verifiedProfileStamp=()=> 'fixture'
          fixture.settings.mirror('audio.blend',true)
          fixture.settings.mirror('general.similar_autoplay',false)
          fixture.api.blendSource=async ref=>({url:location.origin+'/file?ref='+ref,temp:false})
          fixture.api.blendPreviewSource=async ref=>({url:location.origin+'/preview?ref='+ref,temp:false})
          const p=window.p=fixture.player
          p.tracks=['local:1','sc:2','local:1'].map((ref,i)=>({...p.tracks[i%2],ref,duration_ms:60000,available:true}))
          p.context=layers.BUILT_SET
          p.order=[0,1,2]
          p.entryIds=[4,9,12]
          p.ctx=new AudioContext()
          p.mix=p.ctx.createGain()
          p.mix.connect(p.ctx.destination)
          p.audio=new Audio()
          p.setMap.reset()
          window.rendered=[]
          const render=OfflineAudioContext.prototype.startRendering
          OfflineAudioContext.prototype.startRendering=async function(...args){
            const buf=await render.apply(this,args)
            rendered.push({ms:buf.duration*1000,heard:buf.getChannelData(0).some(x=>Math.abs(x)>.001)})
            return buf
          }
          window.accept=() => {
            const from=p.current, to=p.tracks[p.order[p.pos+1]]
            const plan={kind:'smooth',sync:false,bars:4,tempoA:120,tempoB:120,inAtBar:0,beatRatio:1,gainDb:0,
                        shift:0,inMs:4000,outMs:42000+p.pos*2000,endAMs:50000+p.pos*2000}
            p.blend.done={from,to,kind:plan.kind,choice:{plan,bpmA:120,bpmB:120}}
            p.adoptDeck(new Audio(),null,{kind:'file',via:null,quality:'fixture'},to,500,null,layers.privateSession.mark())
          }
        }""")
        page.wait_for_timeout(350)
        page.screenshot(path=out/'before-1280.png',animations='disabled')
        run('accept()')
        run('accept()')
        expect(dialog).to_have_count(0)
        assert run('p.setMap.played.map(row=>row.entries)')==[[4,9],[9,12]]
        run('p.next(false)')
        expect(dialog).to_be_visible()
        assert not calls
        page.screenshot(path=out/'proposal-1280.png',animations='disabled')
        assert run('p.ended && !p.playing && p.pos===2')
        button('Сохранить пару').click()
        expect(button('Убрать из сохранённых пар?')).to_be_visible()
        dialog.get_by_role('button',name='Повторить переход').last.click()
        page.wait_for_function('rendered.length===1')
        assert calls==['sc:2','local:1'],calls
        assert run('rendered[0].heard')
        assert run('p.ended && !p.playing && p.pos===2')
        button('Остановить').click()
        expect(button('Повторить переход')).to_be_visible()
        run('layers.account.sessionGeneration++')
        expect(dialog).to_have_count(0)
        assert run('!p.setMap.played.length && p.setMap.saved.length===1')
        run('p.setMap.open=true')
        expect(dialog).to_be_visible()
        page.set_viewport_size(dict(width=480,height=740))
        page.screenshot(path=out/'saved-480.png',animations='disabled')
        button('Повторить переход').click()
        page.wait_for_function('rendered.length===2')
        assert calls[-2:]==['local:1','sc:2'],calls
        page.keyboard.press('Escape')
        expect(dialog).to_have_count(0)
        run('p.setMap.played=p.setMap.saved; p.onQueueEnd=()=>true; p.ended=false; p.next(false)')
        expect(dialog).to_be_visible()
        assert run('!p.ended')
        run('fixture.api.blendPreviewSource=async()=>null; p.setMap.open=false')
        expect(dialog).to_have_count(0)
        run('p.setMap.open=true')
        expect(button('Повторить переход')).to_be_disabled()
        expect(dialog.locator('small')).to_be_visible()
        run('layers.privateSession.set(true)')
        assert run('!p.setMap.saved.length && !p.setOwner')
        assert not errors, errors
        print('G08 две принятые пары, точный повтор обеих, сохранение, смена сеанса и приватность',run('rendered'))
    finally:
        print(errors)
        browser.close()
