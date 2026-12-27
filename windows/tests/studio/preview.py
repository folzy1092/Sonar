"""Живой редактор переходов, два синтетических файла на локальном транспорте."""
import base64
import io
import math
import os
import sys
import wave
from array import array
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != "127.0.0.1":
    raise ValueError("нужен локальный стенд")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)

def sample(sign):
    # Целая секунда синусоиды. Оба файла имеют один и тот же уровень.
    block = array("h", (int(sign*4000*math.sin(math.tau*64*i/16000)) for i in range(16000)))
    buf = io.BytesIO()
    with wave.open(buf,"wb") as fp:
        fp.setparams((1,2,16000,0,"NONE",""))
        fp.writeframes(block.tobytes()*138)
    return buf.getvalue()

prefix = "sc:" if "--cache" in sys.argv else "local:"
route_name = "/preview?" if prefix == "sc:" else "/file?"
files = {prefix+"1": sample(1), prefix+"2": sample(-1)}
calls, errors = [], []
reject = False
def respond(route):
    url = route.request.url
    if url.startswith(base+route_name):
        ref = parse_qs(urlsplit(url).query)["ref"][0]
        calls.append(ref)
        if reject:
            return route.fulfill(status=404, body=b"")
        return route.fulfill(status=200, content_type="audio/wav", body=files[ref])
    if url.startswith((base+"/", "data:", "blob:")):
        return route.continue_()
    route.abort()

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),args=["--mute-audio"])
    page = browser.new_page(viewport={"width":360,"height":800},reduced_motion="reduce")
    page.set_default_timeout(20000)
    page.on("pageerror", lambda e:(errors.append(str(e)),print("pageerror",e)))
    page.add_init_script("""{
      const original=OfflineAudioContext.prototype.startRendering
      window.renderDelta=null
      OfflineAudioContext.prototype.startRendering=async function(...args){
        const buffer=await original.apply(this,args)
        if (buffer.numberOfChannels!==4) throw Error("ожидали обе версии в одном рендере")
        let side=0,inside=0,first=1e9,last=-1,maxAt=-1, pair=[]
        const rate=buffer.sampleRate
        for(let c=0;c<2;c++){
          const a=buffer.getChannelData(c), b=buffer.getChannelData(c+2)
          for(let i=0;i<a.length;i++){
            const d=Math.abs(a[i]-b[i])
            if(d>0) { first=Math.min(first,i/rate); last=Math.max(last,i/rate) }
            if (i<11*rate || i>a.length-14*rate) {
              if(d>side) {maxAt=i/rate; side=d; pair=[a[i],b[i]]}
            }
            else inside=Math.max(inside,d)
          }
        }
        if(window.exportPair) window.lastPair=buffer
        window.renderDelta={side,inside,first,last,maxAt,pair,duration:buffer.duration}
        return buffer
      }
    }""")
    export = "--export" in sys.argv[2:]
    if export:
        page.add_init_script("window.exportPair=true")
    page.route("**/*", respond)
    page.goto(base+"/tests/studio/preview.html?preview&issue=bass"+("&cache" if prefix=="sc:" else ""),wait_until="domcontentloaded")
    page.locator('html[data-ready="true"]').wait_for()
    page.locator("button.blend").click()
    page.get_by_role("button", name="Подробнее").click()
    details = page.locator(".details")
    print(details.inner_text()[-460:])
    buttons = details.locator("button.act")
    buttons.first.scroll_into_view_if_needed()
    page.screenshot(path=out/"preview.png",animations="disabled")
    # Контроль измерителя. Сравниваем четыре копии одного выхода без обработки.
    control = page.evaluate("""async () => {
      const ctx=new OfflineAudioContext(4, 24000*10, 24000)
      const source=ctx.createOscillator(), gain=ctx.createGain()
      source.frequency.value=64
      gain.gain.value=.14
      const bus=ctx.createChannelMerger(4)
      source.connect(gain)
      for(let i=0;i<4;i++) gain.connect(bus,0,i)
      bus.connect(ctx.destination)
      source.start()
      const b=await ctx.startRendering()
      const a=b.getChannelData(0), c=b.getChannelData(2)
      let delta=0
      for(let i=0;i<a.length;i++) delta=Math.max(delta, Math.abs(a[i]-c[i]))
      return delta
    }""")
    print('same output on two channels',control)
    page.evaluate('window.renderDelta=null')
    before = page.evaluate("testResult")
    assert buttons.count() == 2
    compare = page.get_by_role("button",name="Сравнить бас")
    compare.click()
    back = page.get_by_role("button",name="Вернуться к переходам")
    back.wait_for()
    assert buttons.nth(0).inner_text().splitlines()[-1] == buttons.nth(1).inner_text().splitlines()[-1]
    for lang in ["ru", "en", "uk", "es", "de", "pl"]:
        page.evaluate("(lang)=>setLanguage(lang)",lang)
        buttons.first.scroll_into_view_if_needed()
        assert details.evaluate("(el)=>el.scrollWidth <= el.clientWidth+1"), lang
        page.screenshot(path=out/("preview-"+lang+".png"),animations="disabled")
    page.evaluate("()=>setLanguage('ru')")
    print("six languages, 360px")
    # Ошибка файла и перемотка не меняют выбор.
    reject = True
    buttons.first.click()
    page.get_by_text("Не удалось подготовить фрагменты.",exact=False).wait_for()
    assert calls == [prefix+"1"]
    reject = False
    calls.clear()
    buttons.first.click()
    details.get_by_text("12 с до перехода",exact=False).wait_for()
    assert calls == [prefix+"1",prefix+"2"], calls
    delta = page.evaluate("renderDelta")
    print("before/after transition and during overlap",delta)
    # Даже у дублированного выхода Helium даёт разницу до одного шага PCM16.
    # При точном измерителе требуем точного совпадения вне перехода.
    assert control <= 1/32768
    assert delta["side"] <= (1/32768 if control else 0) and delta["inside"] > 0.01
    if export:
        # Вырезка из действующего стенда. Громкость выравнивается на полных версиях.
        clip = page.evaluate("""async () => {
          const {matchLevels,RATE}=await import('/src/player/blend/preview.ts')
          const pair=window.lastPair, samples=7*RATE, gap=Math.round(.6*RATE)
          if (pair.duration<27 || pair.sampleRate!==RATE) throw Error("неожиданный фрагмент")
          const versions=[0,2].map(start=>({
            numberOfChannels:2,length:pair.length,getChannelData:c=>pair.getChannelData(start+c)
          }))
          const gains=matchLevels(versions)
          const pcm=new DataView(new ArrayBuffer((samples*2+gap)*4))
          versions.forEach((version,k)=>{
            for(let c=0;c<2;c++){
              const data=version.getChannelData(c)
              for(let i=0;i<samples;i++){
                const fade=Math.min(1,i/(.01*RATE),(samples-1-i)/(.01*RATE))
                const level=data[i+20*RATE]*gains[k]*fade
                if (!(Math.abs(level)<=.901)) throw Error('перегрузка')
                pcm.setInt16(((samples+gap)*k+i)*4+c*2,Math.round(level*32767),true)
              }
            }
          })
          const bytes=new Uint8Array(pcm.buffer)
          let binary=""
          for(let i=0;i<bytes.length;i+=8192)
            binary+=String.fromCharCode(...bytes.subarray(i,i+8192))
          return {rate:RATE,gains,content:btoa(binary)}
        }""")
        data = base64.b64decode(clip["content"],validate=True)
        rate = clip["rate"]
        assert len(data) == 4*round(rate*14.6)
        assert data[:4*7*rate] != data[-4*7*rate:]
        assert not any(data[4*7*rate:-4*7*rate])
        print("full clip gains",clip["gains"])
        with wave.open(str(out/"bass-ab.wav"),"wb") as fp:
            fp.setparams((2,2,rate,0,"NONE",""))
            fp.writeframes(data)
    assert buttons.first.get_attribute("aria-pressed") == "true"
    buttons.nth(1).click()
    page.wait_for_timeout(100)
    assert buttons.nth(1).get_attribute("aria-pressed") == "true"
    assert len(calls) == 2
    page.evaluate("cancelPreview()")
    details.locator('button.act[aria-pressed="true"]').wait_for(state="detached")
    back.click()
    compare.wait_for()
    assert buttons.nth(0).inner_text().splitlines()[-1] != buttons.nth(1).inner_text().splitlines()[-1]
    assert before == page.evaluate("testResult")
    assert page.evaluate("writes") == [] and not errors, errors
    print("both clips rendered, no duplicate file reads, failed read retried, seeking stopped B, original plan unchanged")
    browser.close()
