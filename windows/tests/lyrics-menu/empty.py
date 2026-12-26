"""Run against the Vite fixture, with SONAR_CHROMIUM pointing to Helium."""
import os
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5173/tests/lyrics-menu/smoke.html")
shots = os.getenv("SONAR_SHOTS")


def answer(value, index=0):
    page.wait_for_function("i => window.lookupTest.pending.length > i", arg=index)
    page.evaluate("([i, value]) => lookupTest.pending.splice(i, 1)[0](value)", [index, value])


def switched(ref):
    page.evaluate("ref => lookupTest.select(ref)", ref)
    page.wait_for_function("ref => fixture.lyrics.ref === ref", arg=ref)


def empty():
    expect(panel.locator(".sample,.section,.switches,.offset-card,[data-select],.views")).to_have_count(0)
    expect(panel.get_by_text("Карточка со строками")).to_have_count(0)
    expect(panel.get_by_text("Здесь появится строка песни")).to_have_count(0)
    expect(page.locator(".fs .body .art")).to_be_visible()
    expect(page.locator(".fs .lyrics-col")).to_have_count(0)
    expect(panel.get_by_role("button")).to_have_count(2)
    assert page.evaluate("fixture.lyrics.view") == mode
    assert page.evaluate("fixture.calls['lyrics.view'] === undefined")


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
    for mode, width in [("lyrics", 800), ("both", 1322)]:
        errors = []
        page = browser.new_page(viewport={"width": width, "height": 540}, locale="ru-RU")
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.goto(url + "?lookup")
        page.wait_for_function("window.lookupTest?.pending.length === 1")
        page.evaluate("mode => {fixture.lyrics.view = mode;fixture.settings.set('appearance.font_size', 20)}", mode)
        trigger = page.get_by_role("button", name="Вид и текст", exact=True)
        trigger.press("Enter")
        panel = page.get_by_role("dialog", name="Вид и текст")
        expect(panel).to_be_visible()
        empty()
        answer("failed")
        expect(panel.get_by_text("Не удалось проверить", exact=True)).to_be_visible()
        retry = panel.get_by_role("button", name="Найти текст заново", exact=True)
        retry.press("Enter")
        assert page.evaluate("fixture.calls.refresh")
        empty()
        answer("blank")
        expect(panel.get_by_text("Текст не найден", exact=True)).to_be_visible()
        empty()
        if shots:
            out = Path(shots) / f"lyrics-empty-{width}.png"
            out.parent.mkdir(parents=True, exist_ok=True)
            page.screenshot(path=str(out), animations="disabled")
        assert panel.evaluate("el => el.offsetHeight < 210 && el.scrollWidth <= el.clientWidth")
        panel.get_by_role("button", name="Закрыть").focus()
        page.keyboard.press("Tab")
        if panel.locator(".scroll").evaluate("el=>el===document.activeElement"):
            page.keyboard.press("Tab")
        expect(retry).to_be_focused()
        retry.press("Space")
        answer("error")
        expect(panel.get_by_text("Не удалось проверить", exact=True)).to_be_visible()
        retry.click()
        answer("missing")
        expect(panel.get_by_text("Текст не найден", exact=True)).to_be_visible()
        retry.click()
        switched("sc:101")
        answer("Первый текст", 1)
        expect(panel.locator(".sample-line")).to_have_text("Первый текст")
        answer("Чужой текст")
        expect(panel.locator(".sample-line")).to_have_text("Первый текст")
        expect(page.get_by_text("Чужой текст")).to_have_count(0)
        panel.get_by_role("button", name="Стиль текста").click()
        switched("sc:102")
        empty()
        answer("missing")
        retry.click()
        answer("Новый текст")
        expect(panel.locator(".sample-line")).to_have_text("Новый текст")
        expect(page.locator(".fs .lyrics-col")).to_be_visible()
        expect(page.locator(".fs .body .art")).to_have_count(0 if mode == "lyrics" else 1)
        switched("sc:101")
        expect(panel.locator(".sample-line")).to_have_text("Первый текст")
        assert page.evaluate("fixture.lyrics.view") == mode
        assert page.evaluate("fixture.calls.playToggle") == 0
        page.keyboard.press("Escape")
        expect(trigger).to_be_focused()
        assert not errors, errors
        page.close()
    browser.close()
    print("PASS: empty / error / retry / late result / stored mode / focus")
