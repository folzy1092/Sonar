"""Живой редактор переходов, два синтетических файла на локальном транспорте."""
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

files = {"local:1": sample(1), "local:2": sample(-1)}
calls, errors = [], []
reject = False
def respond(route):
    url = route.request.url
    if url.startswith(base+"/file?"):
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
        window.renderDelta={side,inside,first,last,maxAt,pair,duration:buffer.duration}
        return buffer
      }
    }""")
    page.route("**/*", respond)
    page.goto(base+"/tests/studio/preview.html?preview&issue=bass",wait_until="domcontentloaded")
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
    assert calls == ["local:1"]
    reject = False
    calls.clear()
    buttons.first.click()
    details.get_by_text("12 с до перехода",exact=False).wait_for()
    assert calls == ["local:1","local:2"], calls
    delta = page.evaluate("renderDelta")
    print("before/after transition and during overlap",delta)
    # Даже у дублированного выхода Helium даёт разницу до одного шага PCM16.
    # При точном измерителе требуем точного совпадения вне перехода.
    assert control <= 1/32768
    assert delta["side"] <= (1/32768 if control else 0) and delta["inside"] > 0.01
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
