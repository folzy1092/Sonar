"""Слепая оценка. Тестовые голоса не являются ответами слушателя."""
import io
import json
import math
import os
import sys
import wave
from array import array
from pathlib import Path
from playwright.sync_api import sync_playwright

page_path = Path(sys.argv[1]).resolve()
out = page_path.parent / "listen"
out.mkdir(exist_ok=True)
errors, requests = [], []

def signal(index):
    buf=io.BytesIO()
    rate=11025
    block=array("h")
    for i in range(rate*2):
        t=i/rate
        phase=t%(.5 if index%2==0 else .6)
        pulse=math.exp(-phase*45)
        block.append(round(2400*math.sin(math.tau*(180+index*3)*t)+
                           8200*pulse*math.cos(math.tau*76*phase)))
    with wave.open(buf,"wb") as fp:
        fp.setparams((1,2,rate,0,"NONE",""))
        fp.writeframes(block.tobytes()*50)
    return {"name":"private-source-%d.wav"%index,"mimeType":"audio/wav","buffer":buf.getvalue()}

with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),args=["--mute-audio"])
    page=browser.new_page(viewport={"width":360,"height":780},reduced_motion="reduce")
    page.set_default_timeout(30000)
    page.on("pageerror",lambda e:errors.append(str(e)))
    page.on("request",lambda req:requests.append(req.url))
    # Ускоряем только выход в автоматической проверке кнопок. OfflineAudioContext
    # выполняет обе версии в полном объёме. Физическое прослушивание сюда не входит.
    page.add_init_script("""{
      window.scheduled=[]
      const start=AudioBufferSourceNode.prototype.start
      AudioBufferSourceNode.prototype.start=function(...args){
        if(this.context instanceof AudioContext) {
          scheduled.push({seconds:this.buffer.duration,channels:this.buffer.numberOfChannels})
          this.playbackRate.value=128
        }
        return start.apply(this,args)
      }
    }""")
    page.goto(page_path.as_uri())
    get=lambda name:page.locator("#"+name)
    def check_width():
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth"),page.viewport_size
    def prepare():
        get("prepare").click()
        page.locator("#inputs:enabled").wait_for(state="attached")
    def pick(a,b):
        get("left").set_input_files(signal(a))
        get("right").set_input_files(signal(b))
    def expect_error(message):
        prepare()
        assert message in get("error").inner_text(),get("error").inner_text()
        assert get("trial").is_hidden()
    print("starting",flush=True)
    check_width()
    page.screenshot(path=out/"start.png",full_page=True)
    pick(0,0)
    expect_error("один файл")
    get("right").set_input_files({"name":"empty.wav","mimeType":"audio/wav","buffer":b"corrupt"})
    expect_error("не прочитал")
    get("right").set_input_files(signal(1))
    get("a-cues").set_input_files({"name":"time.json","mimeType":"application/json","buffer":b'[{"startMs":2,"endMs":1}]'})
    expect_error("интервалы")
    get("a-cues").set_input_files([])
    for n in range(12):
        pick(n*2,n*2+1)
        assert get("cues").is_hidden()==(n%3==2)
        if n%3==0:
            get("a-cues").set_input_files({"name":"voice.json","mimeType":"application/json","buffer":b'[{"startMs":73000,"endMs":86000}]'})
            get("b-cues").set_input_files({"name":"voice.json","mimeType":"application/json","buffer":b'[{"startMs":200,"endMs":9400}]'})
        prepare()
        assert get("trial").is_visible(),get("error").inner_text()
        assert get("same").is_disabled()
        if n==0:
            get("p0").click()
            get("stop").click()
            assert get("same").is_disabled()
            page.screenshot(path=out/"trial.png",full_page=True)
            check_width()
            get("replace").click()
            assert get("left").input_value()==""
            pick(0,1)
            prepare()
        for i in range(2):
            get("p%d"%i).click()
            page.locator("#stop:disabled").wait_for()
            if i==0:
                assert get("same").is_disabled()
        assert get("same").is_enabled(),get("error").inner_text()
        get("fault-1-0").check()
        get(["v0","v1","same"][n%3]).click()
        assert get("count").inner_text()==str(n+1)+" из 12"
        if n==0:
            pick(0,1)
            expect_error("уже оценил")
        print(n+1,"pairs",flush=True)
    with page.expect_download() as dl:
        get("save").click()
    data=dl.value.path().read_text()
    obj=json.loads(data)
    assert "private-source" not in data and ".wav" not in data and "key" not in data
    assert len(obj["answers"])==12
    for i,row in enumerate(obj["answers"]):
        assert sorted(row["order"])==["1.1.1+430","dev"]
        assert row["issues"]==[[],["Обрезано слово"]]
        assert row["preference"]==(row["order"][i%3] if i%3<2 else "Одинаково")
        assert row["cues"]==(i%3==0 and i>0)
        assert all(45<p["seconds"]<=150 for p in row["plans"])
    clips=page.evaluate("scheduled")
    assert len(clips)==25 and all(c["seconds"]>45 and c["channels"]==2 for c in clips)
    assert set(requests)=={page_path.as_uri()},requests
    assert not errors,errors
    check_width()
    print(len(clips),"starts, no network, complete anonymous export; automated choices discarded")
    browser.close()
