"""Browser smoke test using the real FullPlayer and stubbed backend.
Run npm run dev, then python tests/lyrics-menu/smoke.py (Python Playwright).
Set SONAR_CHROMIUM for a local Chromium or SONAR_SHOTS for optional screenshots.
"""
import os
from pathlib import Path

from playwright.sync_api import expect, sync_playwright


URL = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5173/tests/lyrics-menu/smoke.html")
SHOTS = os.getenv("SONAR_SHOTS")


def capture(page, name):
    if SHOTS:
        out = Path(SHOTS) / (name + ".png")
        out.parent.mkdir(parents=True, exist_ok=True)
        page.screenshot(path=str(out), animations="disabled")


def open_menu(page):
    trigger = page.get_by_role("button", name="Вид и текст", exact=True)
    trigger.click()
    panel = page.get_by_role("dialog", name="Вид и текст", exact=True)
    expect(panel).to_be_focused()
    expect(trigger).to_have_attribute("aria-expanded", "true")
    page.wait_for_function("""() => document.querySelector('.looks')?.getAnimations()
      .every(animation => animation.playState === 'finished')""")
    return trigger, panel


def check_bounds(panel, width, height):
    # Svelte can attach the intro one frame after the element becomes visible.
    panel.page.wait_for_function("""() => {
      const el = document.querySelector('.looks')
      return el && Math.abs(el.getBoundingClientRect().width - el.offsetWidth) < 0.5
    }""")
    rect = panel.bounding_box()
    assert rect is not None
    assert rect["x"] >= 7 and rect["y"] >= 7, rect
    assert rect["x"] + rect["width"] <= width - 7 and rect["y"] + rect["height"] <= height - 7, rect
    # Same width as Blend; height comes from content, only capped by real room.
    assert 339 <= rect["width"] <= 341, rect
    assert panel.locator(".scroll").evaluate("el => el.scrollWidth <= el.clientWidth + 1")


def check_heart(page):
    button = page.locator("button.g-btn.heart")
    glyph = button.locator(".heart-fill")
    expect(button).to_have_attribute("aria-pressed", "false")
    expect(glyph).to_have_css("opacity", "0")
    width = button.evaluate("el => el.offsetWidth")
    button.hover()
    expect(glyph).to_have_css("opacity", "0.52")
    assert glyph.evaluate("""el => [...el.querySelectorAll('path')].some(path =>
      getComputedStyle(path).fill !== 'none' && path.isPointInFill(new DOMPoint(12, 12)))""")
    assert button.evaluate("el => el.offsetWidth") == width
    page.mouse.move(4, 4)
    expect(glyph).to_have_css("opacity", "0")
    button.focus()
    page.keyboard.press("Tab")
    page.keyboard.press("Shift+Tab")
    expect(button).to_be_focused()
    expect(button).to_have_css("outline-style", "solid")
    expect(glyph).to_have_css("opacity", "0.52")
    expect(button).to_have_attribute("aria-label", "В Любимые")
    expect(button).to_have_attribute("aria-pressed", "false")
    assert page.evaluate("fixture.calls.likes ?? 0") == 0
    page.keyboard.press("Tab")
    button.click()
    page.mouse.move(4, 4)
    expect(button).to_have_attribute("aria-pressed", "true")
    expect(glyph).to_have_css("opacity", "1")
    button.click()
    page.mouse.move(4, 4)
    expect(button).to_have_attribute("aria-pressed", "false")
    expect(glyph).to_have_css("opacity", "0")
    assert page.evaluate("fixture.calls.likes === 2 && !fixture.calls.liked"), page.evaluate("fixture.calls")


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
    errors = []
    for width, height, fontsize, light, calm in [
        (1322, 761, 16, False, False),
        (1280, 720, 16, True, False),
        (1440, 900, 16, False, False),
        (1920, 1080, 16, False, False),
        # Доступная область при масштабе Windows 125% на 720p, 900p и 1080p.
        (1024, 576, 16, True, True),
        (1152, 720, 16, False, False),
        (1536, 864, 16, True, False),
        (1058, 609, 20, True, True),
        (800, 450, 20, False, True),
    ]:
        page = browser.new_page(viewport={"width": width, "height": height}, locale="ru-RU",
                                reduced_motion="reduce" if calm else "no-preference")
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(URL)
        page.wait_for_function("fixture.settings.loaded")
        page.evaluate("""([size, light]) => {
          fixture.settings.set('appearance.font_size', size)
          fixture.settings.set('appearance.mode', light ? 'light' : 'dark')
        }""", [fontsize, light])
        page.evaluate("""() => {
          window.lyricsIntro = []
          window.addEventListener('introstart', e => {
            if (e.target?.classList?.contains('looks')) requestAnimationFrame(() => {
              lyricsIntro = e.target.getAnimations().flatMap(a => a.effect.getKeyframes())
            })
          }, true)
        }""")
        if width in (1280, 1322, 1024):
            check_heart(page)
        trigger, panel = open_menu(page)
        page.wait_for_function("lyricsIntro.length > 0")
        assert page.evaluate("lyricsIntro.some(k => k.transform != null)") == (not calm)
        assert page.locator("html").evaluate("el => el.classList.contains('light')") == light
        check_bounds(panel, width, height)
        assert panel.bounding_box()["y"] + panel.bounding_box()["height"] <= trigger.bounding_box()["y"] - 6
        capture(page, f"lyrics-menu-{width}x{height}-{'light' if light else 'dark'}")
        scroll = panel.locator(".scroll")
        actions = panel.get_by_role("button", name="Карточка со строками")
        slider = panel.get_by_role("slider", name="Смещение текста, мс")
        if fontsize == 16 and height >= 720:
            # With default text size, see the offset and all actions without scrolling.
            assert scroll.evaluate("el => el.scrollHeight <= el.clientHeight + 1"), (width, height, panel.bounding_box(), scroll.evaluate("el => [el.clientHeight, el.scrollHeight, Array.from(el.children, section => [section.className, section.offsetHeight]) ]"))
            bottom = panel.bounding_box()["y"] + panel.bounding_box()["height"]
            for item in (slider, actions):
                assert item.bounding_box()["y"] + item.bounding_box()["height"] <= bottom
        else:
            # At 125% or in little vertical room, scroll inside the window only.
            assert scroll.evaluate("el => el.scrollHeight > el.clientHeight")
            actions.scroll_into_view_if_needed()
            assert actions.bounding_box()["y"] + actions.bounding_box()["height"] <= height
            assert scroll.evaluate("el => el.scrollTop > 0")
        close = panel.get_by_role("button", name="Закрыть")
        assert close.bounding_box()["y"] >= panel.bounding_box()["y"]
        page.keyboard.press("Escape")
        expect(panel).to_be_hidden()
        expect(trigger).to_be_focused()
        assert page.evaluate("fixture.lyrics.fullscreen") is True
        page.close()

    page = browser.new_page(viewport={"width": 1058, "height": 609}, locale="ru-RU")
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(URL)
    trigger, panel = open_menu(page)

    page.set_viewport_size({"width": 800, "height": 450})
    page.wait_for_function("document.querySelector('.looks').getBoundingClientRect().right <= innerWidth - 7")
    check_bounds(panel, 800, 450)
    page.set_viewport_size({"width": 1058, "height": 609})
    page.wait_for_function("document.querySelector('.looks').getBoundingClientRect().right > 800")

    page.keyboard.press("Tab")
    expect(panel.get_by_role("button", name="Закрыть")).to_be_focused()
    mode = panel.get_by_role("button", name="Только текст")
    expect(mode).to_have_text("Текст")
    mode.focus()
    page.keyboard.press("Tab")
    expect(panel.get_by_role("button", name="S", exact=True)).to_be_focused()
    mode.press("Space")
    expect(mode).to_have_attribute("aria-pressed", "true")
    assert page.evaluate("fixture.calls['lyrics.view']") == "lyrics"
    size = panel.get_by_role("button", name="XL", exact=True)
    size.press("Space")
    expect(size).to_have_attribute("aria-pressed", "true")
    assert page.evaluate("fixture.calls['lyrics.size']") == "XL"
    assert panel.locator(".sample-line").evaluate("el => getComputedStyle(el).fontSize") == "24px"
    assert panel.locator(".sample-line").evaluate("el => getComputedStyle(el).whiteSpace === 'nowrap' && el.scrollWidth > el.clientWidth")
    old_preview = panel.locator(".sample-line").inner_text()
    page.evaluate("fixture.lyrics.line = 1")
    expect(panel.locator(".sample-line")).to_have_text(old_preview)

    style = panel.get_by_role("button", name="Стиль текста")
    style.press("ArrowDown")
    expect(panel.get_by_role("listbox", name="Стиль текста")).to_be_visible()
    page.keyboard.press("Home")
    page.keyboard.press("Enter")
    expect(style).to_have_attribute("aria-expanded", "false")
    expect(style).to_be_focused()
    assert page.evaluate("fixture.calls['lyrics.style']") == "normal"
    animation = panel.get_by_role("button", name="Анимация")
    animation.click()
    expect(panel.get_by_role("listbox", name="Анимация")).to_be_visible()
    page.keyboard.press("Escape")
    expect(animation).to_be_focused()
    expect(panel).to_be_visible()
    animation.click()
    page.keyboard.press("End")
    page.keyboard.press("Enter")
    assert page.evaluate("fixture.calls['lyrics.animation']") == "ladder"

    sync = panel.get_by_role("button", name="Подсветка текста")
    sync.click()
    panel.get_by_role("option", name="По строкам").click()
    assert page.evaluate("fixture.calls['lyrics.mode']") == "lines"
    slider = panel.get_by_role("slider", name="Смещение текста, мс")
    slider.scroll_into_view_if_needed()
    slider.focus()
    page.keyboard.press("ArrowRight")
    page.keyboard.press("Shift+ArrowRight")
    expect(slider).to_have_attribute("aria-valuenow", "110")
    rail = panel.locator(".offset-card .track").bounding_box()
    page.mouse.move(rail["x"] + rail["width"] * .5, rail["y"] + rail["height"] * .5)
    page.mouse.down()
    page.mouse.move(rail["x"] + rail["width"] * .75, rail["y"] + rail["height"] * .5)
    page.mouse.up()
    expect(slider).to_have_attribute("aria-valuenow", "1000")
    assert page.evaluate("fixture.calls['sc:42']") == 1000
    panel.get_by_role("button", name="Сбросить смещение").click()
    expect(slider).to_have_attribute("aria-valuenow", "0")

    # По действующей политике клипы не входят в меню текста.
    expect(panel.locator("button[aria-controls=lyrics-video]")).to_have_count(0)
    expect(panel.get_by_role("textbox", name="Ссылка на YouTube")).to_have_count(0)

    translation = panel.get_by_role("switch", name="Перевод", exact=False)
    translation.press("Space")
    expect(translation).to_have_attribute("aria-checked", "true")
    page.wait_for_function("fixture.lyrics.translation?.[0] === 'Translation 1'")
    translit = panel.get_by_role("switch", name="Транслитерация")
    translit.click()
    expect(translit).to_have_attribute("aria-checked", "true")
    panel.get_by_role("button", name="Найти текст заново").click()
    expect(panel.get_by_role("status")).to_have_text("Текст актуален")
    assert page.evaluate("fixture.calls.refresh") is True
    panel.get_by_role("button", name="Карточка со строками").click()
    expect(panel).to_be_hidden()
    assert page.evaluate("fixture.lyricPick.on") is True
    assert page.evaluate("fixture.calls.playToggle") == 0
    page.locator(".fs").press("Space")
    assert page.evaluate("fixture.calls.playToggle") == 1
    page.evaluate("fixture.lyricPick.cancel()")

    # Right click near the top opens below the pointer, not at a stale button position.
    page.evaluate("window.originalText = fixture.lyrics.data; fixture.lyrics.data = null; fixture.lyrics.status = 'none'")
    page.mouse.click(100, 60, button="right")
    expect(panel).to_be_visible()
    page.wait_for_function("document.querySelector('.looks').getAnimations().every(a => a.playState === 'finished')")
    check_bounds(panel, 1058, 609)
    assert panel.bounding_box()["y"] >= 69
    expect(panel.get_by_role("slider")).to_have_count(0)
    expect(panel.get_by_role("button", name="Карточка со строками")).to_have_count(0)
    expect(panel.get_by_role("button", name="Найти текст заново")).to_be_visible()
    page.mouse.click(800, 70)
    expect(panel).to_be_hidden()
    expect(trigger).to_have_attribute("aria-expanded", "false")

    page.evaluate("fixture.lyrics.data = originalText; fixture.lyrics.status = 'ready'")
    trigger, panel = open_menu(page)
    localized = page.locator('[data-local-menu="lyrics"]')
    for code, appearance, heading in [
        ("en", "View and lyrics", "Lyrics"), ("uk", "Вигляд і текст", "Текст пісні"),
        ("es", "Vista y letra", "Letra de la canción"), ("de", "Ansicht und Songtext", "Songtext"), ("pl", "Widok i tekst", "Tekst piosenki"),
    ]:
        page.evaluate("code => fixture.settings.set('general.language', code)", code)
        expect(localized.get_by_role("region", name=appearance, exact=True)).to_be_visible()
        expect(localized.get_by_role("heading", name=heading, exact=True)).to_be_visible()
        check_bounds(localized, 1058, 609)
    expect(page.locator('iframe[src*="/embed/"]')).to_have_count(0)
    # Same FullPlayer and actual global listeners: neighboring controls must keep Space.
    page.close()
    page = browser.new_page(viewport={"width": 1322, "height": 761}, locale="ru-RU")
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(URL)
    page.wait_for_function("fixture.settings.loaded")
    for name in ("Скорость и тональность", "Сведение"):
        page.get_by_role("button", name=name, exact=True).press("Space")
        sound = page.get_by_role("dialog", name=name, exact=True)
        expect(sound).to_be_visible()
        switch = sound.locator('button[role="switch"]:enabled').first
        old = switch.get_attribute("aria-checked")
        switch.press("Space")
        expect(switch).to_have_attribute("aria-checked", "true" if old == "false" else "false")
        assert page.evaluate("fixture.calls.playToggle") == 0
        page.mouse.click(300, 85)
        expect(sound).to_be_hidden()
    page.locator(".fs").press("Space")
    assert page.evaluate("fixture.calls.playToggle") == 1
    assert not errors, errors
    browser.close()
    print("PASS: FullPlayer › appearance; 9 viewports, light/dark, 125%, motion, keyboard, offset, clips off, actions, 6 locales")
