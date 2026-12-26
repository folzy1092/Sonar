"""Оценка пары в реальном меню и контроллере с синтетической очередью, без нативного звука."""
import json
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
    page.set_default_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    dialog = page.get_by_role("dialog")
    trigger = page.locator('[data-select="blend-feedback"]')
    clear = page.get_by_role("button", name="Снять уточнение для пары")
    all_pairs = page.get_by_role("button", name="Очистить уточнения переходов", exact=True)

    def button(name):
        return page.get_by_role("button", name=name, exact=True)

    def load(params):
        page.goto(base+"/tests/studio/feedback.html?"+params, wait_until="domcontentloaded")
        page.locator('html[data-ready="true"]').wait_for()
        page.locator("button.blend").click()
        dialog.wait_for()

    def status(count):
        page.locator(f'html[data-count="{count}"]').wait_for()
        assert page.evaluate("window.writes") == []
        assert dialog.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
        return page.evaluate("window.testResult")

    def shoot(name):
        dialog.evaluate("""async el => {
          await document.fonts.ready
          await new Promise(requestAnimationFrame)
          await Promise.allSettled(el.getAnimations({subtree:true})
            .filter(a=>Number.isFinite(a.effect?.getComputedTiming().endTime)).map(a=>a.finished))
        }""")
        dialog.screenshot(path=out/(name+".png"), animations="disabled")

    load("baseline=yes")
    assert trigger.count() == 0
    baseline = status(0)
    shoot("before")
    results = {}
    for i, issue in enumerate(("entry", "voice", "bass", "tempo", "length")):
        load("issue="+issue)
        before = status(0)
        if i == 0:
            assert baseline == before
            shoot("after")
            trigger.press("Enter")
            assert page.get_by_role("option").count() == 5
            shoot("reasons")
            page.keyboard.press("Escape")
            assert trigger.evaluate("el=>document.activeElement===el")
            assert dialog.is_visible()
            trigger.press("Enter")
            page.keyboard.press("Home")
            page.keyboard.press("Enter")
        else:
            trigger.click()
            page.get_by_role("option").nth(i).click()
        after = status(1)
        actual = dialog.get_by_text("Без уточнения", exact=False)
        actual.wait_for()
        actual.scroll_into_view_if_needed()
        assert "С уточнением" in actual.inner_text()
        assert before != after
        assert clear.count() == 2
        shoot(issue)
        if issue == "entry":
            assert before["inMs"] == 0 and after["inMs"] == 1875
            page.evaluate("changeOwner('owner-b')")
            page.locator('html[data-owner="owner-b"]').wait_for()
            assert status(0) == before
            page.evaluate("changeOwner('owner-a')")
            page.locator('html[data-owner="owner-a"]').wait_for()
            assert status(1) == after
            page.evaluate("privacy(true)")
            assert status(0) == before
            assert trigger.count() == 0
            page.evaluate("privacy(false)")
            assert status(1) == after
            load("issue=entry")
            assert status(1) == after
            all_pairs.click()
            page.get_by_role("alertdialog").wait_for()
            button("Отмена").click()
            page.get_by_role("alertdialog").wait_for(state="detached")
            dialog.wait_for(state="detached")
            page.locator("button.blend").click()
            dialog.wait_for()
            assert status(1) == after
            all_pairs.click()
            page.get_by_role("alertdialog").wait_for()
            button("Очистить").click()
            page.get_by_role("alertdialog").wait_for(state="detached")
            dialog.wait_for(state="detached")
            page.locator("button.blend").click()
            dialog.wait_for()
        else:
            if issue == "voice":
                assert before["vocal"] < after["vocal"]
            if issue == "bass":
                assert before["mode"] == "smooth" and after["mode"] == "bass"
            if issue == "tempo":
                assert before["sync"] and not after["sync"]
            if issue == "length":
                assert after["overlapMs"] < before["overlapMs"]
            clear.last.click()
        assert status(0) == before
        results[issue] = {"initial":before, "chosen":after, "restored":True}
        print(issue, before, after)
    page.set_viewport_size({"width": 360, "height": 800})
    load("theme=sonar&mode=light")
    for lang in ("de", "es", "uk", "pl", "en", "ru"):
        page.evaluate("lang=>setLanguage(lang)", lang)
        trigger.click()
        page.get_by_role("option").first.wait_for()
        assert page.get_by_role("option").count() == 5
        assert dialog.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
        if lang == "de":
            shoot("narrow-de")
        page.keyboard.press("Escape")
    assert not errors, errors
    (out/"results.json").write_text(json.dumps(results, indent=2))
    print("OK, 5 причин, 6 языков, клавиатура, смена владельца, очистка и откат")
    browser.close()
