"""G06. Настоящие меню, контроллер очереди и выбор пары. Транспорт и анализ изолированы."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce")
    page.set_default_timeout(16000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    dialog = page.get_by_role("dialog")
    action = dialog.locator(".party-action")
    run = page.evaluate

    def state():
        data = run("live.snapshot()")
        assert len(data["ids"]) == len(set(data["ids"])) == len(data["refs"])
        return data

    def expect(ids):
        s = state()
        assert s["refs"] == ["sc:"+i for i in ids], s
        return s

    def load(query="", start=True):
        page.goto(base+"/tests/studio/feedback.html?party&"+query, wait_until="domcontentloaded")
        page.locator("button.blend").click()
        dialog.wait_for()
        if not start:
            return
        initial = state()
        action.click()
        page.wait_for_function("live.party.active !== null")
        current = state()
        assert current["ids"] == initial["ids"] and current["ms"] == initial["ms"] == 27000, current
        assert current["playing"] and current["context"] == "party:playlist:fixture"
        assert current["title"] != initial["title"]
        return initial

    def shot(name):
        run("document.fonts.ready")
        dialog.evaluate("el => el.scrollTop = el.scrollHeight")
        page.screenshot(path=out/(name+".png"), animations="disabled")

    load("list=12", False)
    assert action.inner_text().strip() == "Свести в сет"
    shot("start")
    action.focus()
    action.press("Enter")
    assert action.inner_text().strip() == "Закончить сет"
    assert expect("12")["manual"] == [False, False]
    run("live.player.removeUpcoming(0)")
    run("live.analyze(2)")
    assert expect("1")["active"]
    run("live.add([2])")
    assert expect("12")["manual"] == [False, True]
    action.click()
    assert state()["context"] == "playlist:fixture" and not state()["active"]
    print("G06: удалённая B не возвращается после анализа. Явное добавление разрешено.")

    old = load("list=123")
    run("live.add([2])")
    run("live.analyze(3)")
    s = expect("123")
    assert s["manual"] == [False,True,False] and s["ids"] == old["ids"]
    run("live.add([2])")
    assert expect("1223")["manual"] == [False,True,True,False]
    run("live.player.removeUpcoming(0, live.player.entryIds[1])")
    assert expect("123")["ids"][1] != old["ids"][1]
    run("live.player.removeUpcoming(0, live.player.entryIds[0])")
    expect("123")
    print("G06: два намеренных повтора, удаление по id, поздняя карта C.")

    old = load()
    run("live.add([5,6])")
    run("live.analyze(4)")
    assert expect("156234")["manual"] == [False,True,True,False,False,False]
    shot("manual")
    run("live.player.next()")
    assert expect("156234")["pos"] == 1
    run("live.player.next()")
    s = expect("156432")
    assert s["pos"] == 2 and s["ids"][3] == old["ids"][3]
    run("live.player.removeUpcoming(0)")
    run("live.analyze(4)")
    assert "sc:4" not in state()["refs"]
    action.click()
    assert not state()["active"] and state()["title"] == "Вечер"
    print("G06: X, Y и возврат к D из очереди. Удалённая D не возвращается.")

    for phase in ("prerolling","running","promoting"):
        load("list=123")
        run("live.player.blend.phase='"+phase+"'")
        run("live.add([2,5])")
        assert expect("1253")["manual"][1:3] == [True,True]
        run("live.analyze(3)")
        expect("1253")
        run("live.player.blend.phase='idle'")
        expect("1253")
    load("list=123")
    run("live.player.blend.phase='running'")
    run("live.add([5])")
    expect("1253")
    run("live.player.blend.phase='idle'")
    run("live.player.next()")
    assert expect("1253")["pos"] == 1
    print("G06: принятый сосед, ручной X, повтор B и три фазы.")

    load("list=123")
    run("live.player.positionMs=150000")
    run("live.analyze(3)")
    expect("123")
    run("live.player.removeUpcoming(0)")
    run("window.snap=live.player.snapshotQueue()")
    run("live.player.playList([live.track(6)],0,'room:fixture','Вечер')")
    run("live.analyze(2)")
    assert expect("6")["active"] and not action.count()
    run("live.player.restoreQueue(window.snap,false)")
    assert expect("13")["active"]
    prior = state()["ids"][1]
    run("live.player.playList(live.source,0,'playlist:fixture','Вечер')")
    run("id=>live.player.playNextFromMenu(live.track(3),id)", prior)
    assert not expect("123")["active"]
    run("live.analyze(3)")
    assert not expect("123")["active"]
    print("G06: комната, возврат по id и смена списка с тем же именем.")

    for phase in ("prerolling", "running"):
        old = load("list=123")
        run("live.player.blend.phase='"+phase+"'")
        run("live.player.removeUpcoming(0)")
        expect("123")
        run("id => live.player.removeUpcoming(0,id)",old["ids"][2])
        expect("12")
        run("live.player.blend.phase='promoting'")
        run("live.player.pos=1")
        run("live.add([4])")
        run("live.player.removeUpcoming(0)")
        expect("12")
    print("G06: принятую B нельзя снять до передачи, C после неё можно.")

    load("locked",False)
    assert action.is_disabled() and "Только с Sonar Deep" in dialog.inner_text()
    run("live.party.start()")
    assert not state()["active"]
    load("list=1",False)
    assert action.is_disabled()
    assert "с двумя доступными треками" in dialog.inner_text()
    run("live.add([2,3])")
    assert expect("123")["manual"] == [False,True,True]
    assert action.is_disabled() and "Запусти плейлист" in dialog.inner_text()
    load("room",False)
    assert not action.count()
    for lang, w, h in [("ru",1280,720),("de",320,640),("en",390,760),("pl",1920,1080),
                       ("uk",1240,800),("es",1340,1240)]:
        page.set_viewport_size({"width":w,"height":h})
        load("list=123&lang="+lang+"&theme="+("classic" if w%3 else "sonar"),False)
        if lang == "de":
            run("document.documentElement.style.setProperty('--fs','1.25')")
        action.focus()
        action.press("Enter")
        assert state()["active"]
        assert action.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
        assert dialog.evaluate("el=>el.scrollWidth<=el.clientWidth+1"),lang
        shot("active-"+lang)
        action.press("Enter")
        assert not state()["active"]
        page.keyboard.press("Escape")
        assert page.locator("button.blend").evaluate("el=>document.activeElement===el")
    assert not errors, errors
    print("G06: шесть языков, фокус и клавиатура.")
    browser.close()
