"""UX-03. Главная, предварительный подбор и работающая очередь. Сеть за пределами стенда закрыта."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != "127.0.0.1":
    raise ValueError("нужен локальный стенд")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)


def check_lyrics(page):
    """WIN-A08. Пустой ответ, ошибка, текст из Sonar и повторный сбой."""
    page.evaluate("""async () => {
        const {api} = await import('/src/lib/api.ts')
        const {player, lyrics} = fixture
        player.playing = false
        lyrics.view = 'both'
        window.replies = ['error', 'found', 'error']
        api.lyrics = async () => {
            const result = replies.shift()
            if (result === 'error') throw new Error('fixture')
            return {revision:5,refresh_outcome:result,lyrics:{
                source:'sonar',isSynced:true,lines:[{time:0,duration:300,text:'Строка стенда',isBackground:false}]
            }}
        }
        lyrics.open()
    }""")
    page.get_by_role("button",name="Вид и текст",exact=True).click()
    panel = page.get_by_role("dialog",name="Вид и текст",exact=True)
    panel.get_by_text("Текст не найден",exact=True).wait_for()
    retry = panel.locator(".act.search")
    retry.click()
    panel.get_by_text("Не удалось проверить",exact=True).wait_for()
    retry.click()
    panel.get_by_text("Текст добавлен в Sonar",exact=True).wait_for()
    assert page.evaluate("fixture.lyrics.data.lines[0].text") == "Строка стенда"
    retry.click()
    panel.get_by_text("Не удалось проверить",exact=True).wait_for()
    assert page.evaluate("fixture.lyrics.data.lines[0].text") == "Строка стенда"
    assert page.evaluate("replies.length") == 0
    assert page.evaluate("fixture.clips.released") is False and not page.locator("iframe").count()
    print("lyrics empty, failure, source, retained OK")


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width":1280,"height":720}, reduced_motion="reduce")
    page.set_default_timeout(7000)
    page.set_default_navigation_timeout(45000)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/","data:","blob:")) else r.abort())
    try:
        page.goto(base + "/tests/studio/screens.html",wait_until='commit')
        page.wait_for_function('window.studio && window.fixture?.settings.loaded',timeout=75000)
        page.evaluate("""async () => {
            studio.setup()
            // На стенде отложенное демо обновления может перекрыть меню текста.
            const {updater} = await import('/src/lib/updater.svelte.ts')
            updater.auto = async () => {}
            window.router=(await import('/src/app/router.svelte.ts')).router
            const {api} = await import('/src/lib/api.ts')
            window.wave=(await import('/src/player/my-wave.svelte.ts')).wave
            window.fetches = 0
            api.wavePortion=async ()=>{ fetches++; return fixture.player.tracks.slice(1,20) }
            window.state = () => [fixture.player.current.ref,fixture.player.positionMs,fixture.player.playing,
                                  fixture.player.order,fixture.music]
            window.draws=0
            const clear=CanvasRenderingContext2D.prototype.clearRect
            CanvasRenderingContext2D.prototype.clearRect=function(...args){
                if(this.canvas.matches('.hero-field canvas')) draws++
                return clear.apply(this,args)
            }
            const p=fixture.player
            p.entryIds=p.order.map(i=>i+1001)
            p.playing=true
            fixture.settings.set('appearance.show_sources',true)
        }""")
        page.wait_for_timeout(500)
        before = page.evaluate("state()")
        for surface in ['classic','monolith']:
            page.evaluate("s=>fixture.settings.set('appearance.surface',s)",surface)
            page.wait_for_timeout(350)
            page.screenshot(path=out/f"after-{surface}.png",animations="disabled")
            page.locator(".hero .enter").press("Enter")
            tracks = page.locator(".wave-overview .row")
            tracks.nth(2).wait_for()
            page.wait_for_timeout(400)
            assert page.evaluate("state()") == before
            assert page.locator(".wave-overview .tile").count() > 0
            page.screenshot(path=out/f"wave-{surface}.png",animations="disabled")
            assert tracks.nth(2).evaluate("e=>e.getBoundingClientRect().bottom") < 650
            assert page.evaluate("fetches") == 1
            page.evaluate("draws=0")
            page.wait_for_timeout(700)
            assert page.evaluate("draws") == 0
            page.evaluate("router.back()")
            page.locator(".hero .enter").wait_for()
        page.locator(".hero .enter").click()
        page.get_by_role("button", name="Обновить подборку").click()
        page.wait_for_function("fetches===2")
        assert page.evaluate("state()") == before
        # На границе декодера фиксируем фактическую команду и первый ref без запуска звука.
        page.evaluate("""() => {
            window.launched = []
            fixture.player.playList = async (tracks,index,source) => launched.push([source,tracks[index].ref])
        }""")
        chosen = page.evaluate("wave.preview[5].ref")
        page.locator(".wave-overview .tile").first.click()
        page.wait_for_function("launched.length===1")
        assert page.evaluate("launched") == [["wave", chosen]]
        page.evaluate("""() => {
            fixture.player.context='wave'
            fixture.player.contextTitle='Sonar Mix'
            fixture.player.order=[0,1,2,3,4,5,6,7,8,9]
        }""")
        page.get_by_text("Дальше в Sonar Mix",exact=True).wait_for()
        assert tracks.first.locator(".title").inner_text()==page.evaluate("fixture.player.tracks[1].title")
        page.mouse.move(2, 2)
        page.evaluate("""() => {
            fixture.player.context=null
            fixture.player.contextTitle=null
            fixture.player.order=fixture.player.tracks.map((_,i)=>i)
            router.go('player')
        }""")
        page.wait_for_timeout(450)
        row = page.locator(".row.queue").first
        row.wait_for()
        page.screenshot(path=out/'after-queue.png',animations="disabled")
        print("wide", row.evaluate("""e=>[e.clientWidth,e.clientHeight,...Array.from(e.querySelectorAll('.like,.src,.art'),x=>[x.className,x.clientWidth,getComputedStyle(x).opacity])]"""))
        assert row.locator(".pill").inner_text() == "5:07"
        assert row.locator(".src").count() == 1
        assert row.locator(".service-name").is_visible()
        assert row.locator(".like").evaluate("e=>e.clientWidth>=40&&Number(getComputedStyle(e).opacity)===1")
        page.locator(".row.queue").nth(1).locator(".like").click()
        assert page.evaluate("fixture.likes.length") == 1
        assert page.evaluate("fixture.music") == []
        page.evaluate("fixture.settings.set('queue.view','normal')")
        assert not row.locator(".art").is_visible()
        page.evaluate("fixture.settings.set('queue.view','extended');router.go('home');studio.queue()")
        narrow = page.locator(".pane .row.queue").first
        narrow.wait_for()
        assert not narrow.locator(".service-name").is_visible()
        assert narrow.locator(".src").count() == 1
        assert narrow.locator(".like").evaluate("e=>Number(getComputedStyle(e).opacity)===1")
        page.screenshot(path=out/'side-queue.png',animations="disabled")
        page.evaluate("fixture.settings.set('appearance.show_sources',false)")
        page.wait_for_function("!document.querySelector('.pane .row.queue .src')")
        check_lyrics(page)
        assert not errors, errors
        print("Mix, reduced motion, queue OK")
    except Exception:
        print(errors)
        page.screenshot(path=out/"failure-wave.png", animations="disabled")
        raise
    finally:
        browser.close()
