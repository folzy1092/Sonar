"""K04, K05, MIX-03. Живая очередь в Helium. Каталог и декодер заменены, без внешних запросов."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
assert urlsplit(base).hostname == "127.0.0.1"
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width":1280,"height":720}, reduced_motion="reduce")
    page.set_default_timeout(10000)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/","data:","blob:")) else r.abort())
    try:
        page.goto(base + "/tests/studio/screens.html",wait_until="commit")
        page.wait_for_function("window.studio && window.fixture?.settings.loaded",timeout=75000)
        run = page.evaluate
        run("""async () => {
          studio.setup()
          studio.updater.auto=async()=>{}
          const {api,player:p}=fixture
          window.wave=studio.wave
          window.requests=[]
          window.loads=[]
          window.player=p
          p.load=async (...args)=>loads.push(args[0])
          const sample=p.tracks[0]
          window.row=(ref,artist)=>({...sample,available:true,ref,artist,artists:[],title:ref,why:{kind:'artist',artist}})
          api.wavePortion=async req=>{
            const n=requests.push(req)
            if (req.source==='yt') return Array.from({length:8},(_,i)=>({
              ...row('yt:'+n+'-'+i,'S'+i),wave_discovery_short:i===0}))
            return Array.from({length:8},(_,i)=>row('sc:'+n+'-'+i,'S'+i))
          }
          wave.init()
          wave.preview=[]
          await wave.start()
          p.positionMs=63000
          p.playing=true
          await p.addToQueue([row('sc:manual','S1')])
          window.state=()=>[p.current.ref,p.entryIds[p.order[p.pos]],p.positionMs,p.playing,loads.length]
          window.future=()=>p.upNext.map(t=>t.ref)
        }""")
        page.wait_for_function("wave.active && !wave.loading")
        before = run("state()")
        assert before[4] == 1
        button = lambda name: page.get_by_role("button", name=name, exact=True)
        button("Подбор музыки").press("Enter")
        panel = page.locator('[data-local-menu="wave"]')
        panel.locator('[data-select="wave-source"]').press("Enter")
        panel.get_by_role("option",name="YouTube Music",exact=True).press("Enter")
        page.wait_for_function("future().some(ref=>ref.startsWith('yt:'))")
        assert run("future().every(ref=>ref==='sc:manual'||ref.startsWith('yt:'))")
        assert run("future().includes('sc:manual')")
        assert run("state()") == before
        page.screenshot(path=out/"source.png")
        panel.get_by_role("button",name="Английский",exact=True).press("Enter")
        page.wait_for_function("requests.at(-1).track_language==='en' && !wave.loading")
        panel.locator("button[data-discovery]").last.press("Enter")
        page.wait_for_function("requests.at(-1).discovery==='high' && !wave.loading")
        page.keyboard.press("Escape")
        page.get_by_text("Новых исполнителей меньше",exact=False).first.wait_for()
        button("Подбор музыки").press("Enter")
        panel.get_by_role("button", name="Спокойное",exact=True).press("Enter")
        page.wait_for_function("requests.at(-1).mode==='calm' && !wave.loading")
        page.keyboard.press("Escape")
        assert run("state()") == before
        run("wave.lessLike(player.upNext.find(t=>t.ref.startsWith('yt:')&&t.artist==='S1'))")
        page.wait_for_function("requests.at(-1).paused_artists?.includes('s1') && !wave.loading")
        assert run("player.upNext.filter(t=>t.artist==='S1').map(t=>t.ref)") == ["sc:manual"]
        page.screenshot(path=out/"feedback.png")
        page.locator(".toast .act").filter(has_text="Отменить").first.click()
        assert run("player.upNext.filter(t=>t.artist==='S1').length") == 2
        assert run("state()") == before
        assert not errors, errors
        print("Source, language, discovery, mood, shortage, collaborators and undo", before, run("state()"))
    finally:
        if errors:
            print(errors[:2])
        print(page.evaluate("window.requests?.map(r=>[r.source,r.mode,r.discovery,r.track_language])"))
        page.screenshot(path=out/"last.png")
        browser.close()
