"""TRIAL10. Захват плеера комнатой и skip ведущего во время чтения или рендера."""
import io
import math
import os
import wave
from array import array
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274").rstrip("/")
assert urlsplit(base).hostname == "127.0.0.1"
sample = io.BytesIO()
with wave.open(sample, "wb") as f:
    f.setparams((1, 2, 16000, 0, "NONE", ""))
    f.writeframes(array("h", (int(4000 * math.sin(math.tau * 96 * i / 16000)) for i in range(16000))).tobytes() * 138)


def serve(route):
    url = route.request.url
    if url.startswith(base + "/file?"):
        return route.fulfill(content_type="audio/wav", body=sample.getvalue())
    if url.startswith((base + "/", "data:", "blob:")):
        return route.continue_()
    return route.abort()


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),
        args=["--mute-audio", "--autoplay-policy=no-user-gesture-required"])
    for stage in ("readA", "readB", "render", "editor"):
        page = browser.new_page(reduced_motion="reduce")
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.route("**/*", serve)
        page.goto(base + "/tests/studio/preview.html?preview&issue=bass", wait_until="domcontentloaded")
        page.locator('html[data-ready="true"]').wait_for()
        page.evaluate("""async stage => {
          if (window.__TAURI_INTERNALS__) throw Error('fixture only')
          const {player:p} = await import('/src/player/player.svelte.ts')
          const {api} = await import('/src/lib/api.ts')
          const {ListeningSession} = await import('/src/player/blend/listen.svelte.ts')
          p.entryIds=[50,51]
          const tracks=p.tracks.slice()
          const first=p.blend.next
          window.tx={reads:[],renders:0,starts:0,dispatches:[],writes:0}
          const hold = new Promise(ok=>window.release=ok)
          const gate=async name=>{ if(name===stage){tx.waiting=true; await hold} }
          const read=api.blendSource
          api.blendSource=async ref=>{
            tx.reads.push(ref)
            await gate(stage==='editor' ? stage : ref==='local:1'?'readA':'readB')
            return read(ref)
          }
          const render=OfflineAudioContext.prototype.startRendering
          OfflineAudioContext.prototype.startRendering=async function(...args){
            tx.renders++
            await gate('render')
            return render.apply(this,args)
          }
          const start=AudioBufferSourceNode.prototype.start
          AudioBufferSourceNode.prototype.start=function(...args){
            if(this.context===p.ctx)tx.starts++
            return start.apply(this,args)
          }
          const save=Storage.prototype.setItem
          Storage.prototype.setItem=function(k,v){
            if(k.startsWith("sonar:preview:")) tx.writes++
            return save.call(this,k,v)
          }
          const listener=new ListeningSession()
          const choices=p.blend.previewChoices()
          if (!first || !choices.length || !p.previewBus) throw Error("missing local plan")
          // Подменён только транспорт получения основного потока. Очередь и сброс дек настоящие.
          api.cacheTracks=async()=>{}
          p.saveState=()=>{}
          p.finishPlay=()=>{}
          p.load=async autoplay=>{tx.dispatches.push([p.current.ref,autoplay])}
          window.skip=async()=>{
            await p.playList(tracks,0,'room:trial10')
            await p.playList(tracks,1,'room:trial10')
            if(p.current.ref!==tracks[1].ref || p.previewBus) throw Error('skip')
            release()
            await window.requested
            await listener.select(0,choices)
            tx.stopped=listener.index===-1 && !listener.loading && !listener.failed
          }
          if(stage!=='editor')window.requested=listener.select(0,choices)
        }""", stage)
        if stage == "editor":
            page.locator("button.blend").click()
            page.get_by_role("button", name="Подробнее").click()
            page.get_by_role("button", name="Настроить пробу").click()
            page.get_by_role("slider", name="Начало перехода").press("ArrowRight")
            page.get_by_role("button", name="Сохранить пробу").click(timeout=5000)
        for _ in range(80):
            if page.evaluate("tx.waiting"): break
            page.wait_for_timeout(100)
        assert page.evaluate("tx.waiting"), page.evaluate("tx")
        page.evaluate("skip()")
        page.wait_for_timeout(240)
        tx = page.evaluate("tx")
        print(stage, tx, errors, flush=True)
        assert tx["stopped"] and not errors and tx["writes"] == tx["starts"] == 0
        assert tx["dispatches"] == [["local:1", False], ["local:2", False]]
        assert len(tx["reads"]) == (1 if stage in ("readA", "editor") else 2)
        assert tx["renders"] == int(stage == "render")
        page.close()
    browser.close()
