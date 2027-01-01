"""Actual FullPlayer card selection and canvas PNG export on synthetic lines only."""
import base64
import os
import struct
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright


URL = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5173/tests/lyrics-menu/smoke.html")
parsed = urlsplit(URL)
assert parsed.hostname == "127.0.0.1"
ORIGIN = f"{parsed.scheme}://{parsed.netloc}/"


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
    page = browser.new_page(viewport={"width": 1322, "height": 761}, locale="ru-RU", reduced_motion="reduce")
    page.route("**/*", lambda route: route.continue_() if route.request.url.startswith((ORIGIN, "data:", "blob:")) else route.abort())
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(URL)
    page.wait_for_function("fixture.settings.loaded")
    run = page.evaluate
    run("""() => {
      const { lyrics, player, api, calls, account } = fixture
      const lines = Array.from({ length: 6 }, (_, i) => ({
        text: i === 5 ? '  ' : 'Синтетическая строка ' + (i + 1),
        time: i * 2, duration: 2, isBackground: false
      }))
      lyrics.data = { source: 'sonar', isSynced: true, lines }
      lyrics.status = 'ready'
      lyrics.setView('cover')
      player.seek = ms => { calls.seek = ms }
      account.shareCode = async () => { throw Error('fixture: no network') }
      api.saveImage = async (name, title, png) => {
        calls.cardFile = { name, title, png }
        return 'synthetic.png'
      }
    }""")
    button = page.get_by_role("button", name="Вид и текст", exact=True)
    menu = page.get_by_role("dialog", name="Вид и текст", exact=True)
    card_button = menu.get_by_role("button", name="Карточка со строками", exact=True)
    bar = page.locator(".pickbar")
    make = bar.get_by_role("button", name="Сделать карточку", exact=True)
    row = lambda i: page.locator(f'.lyrics [data-line="{i}"]')
    def start_card():
        button.click()
        expect(card_button).to_be_visible()
        expect(menu.get_by_role("button", name="Найти текст заново")).to_have_count(0)
        card_button.press("Enter")
        expect(menu).to_be_hidden()
        expect(bar).to_be_visible()
        assert run("fixture.lyricPick.hint === null")

    # Cover-only opens the existing panel, clicking text selects instead of seeking.
    start_card()
    expect(make).to_be_disabled()
    expect(bar).to_contain_text("Выбрано 0 из 4")
    assert run("fixture.lyrics.view") == "both"
    expect(row(0)).to_be_focused()
    row(3).press("Space")
    for i in [0, 2, 1, 4, 5]:
        row(i).click()
    expect(bar).to_contain_text("Выбрано 4 из 4")
    assert run("fixture.lyricPick.picked") == [0, 1, 2, 3]
    row(1).click()
    row(4).click()
    row(5).click()
    assert run("fixture.lyricPick.picked") == [0, 2, 3, 4]
    assert run("fixture.calls.seek == null && fixture.calls.playToggle === 0")

    # Actual dialog image from original renderer; stub only storage and account link.
    make.click()
    dialog = page.get_by_role("dialog", name="Карточка со строками", exact=True)
    image = dialog.locator("img")
    expect(image).to_have_attribute("alt", " / ".join(f"Синтетическая строка {i}" for i in [1, 3, 4, 5]))
    page.wait_for_function("document.querySelector('.card .shot img')?.naturalWidth === 1080")
    assert image.evaluate("el => [el.naturalWidth, el.naturalHeight]") == [1080, 1350]
    dialog.get_by_role("tab", name="Сторис").click()
    page.wait_for_function("document.querySelector('.card .shot img')?.naturalHeight === 1920")
    dialog.get_by_role("button", name="Сохранить", exact=True).click()
    page.wait_for_function("fixture.calls.cardFile?.png")
    saved = run("fixture.calls.cardFile")
    data = base64.b64decode(saved["png"])
    assert data[:8] == b"\x89PNG\r\n\x1a\n" and struct.unpack(">II", data[16:24]) == (1080, 1920)
    assert saved["name"] == "Sonar - Example artist - After the rain"
    dialog.get_by_role("button", name="Закрыть", exact=True).click()
    expect(dialog).to_be_hidden()
    assert run("!fixture.lyricPick.on")

    # Right click consumes precisely the selected line, never a stale hint.
    row(2).click(button="right")
    card_button.click()
    expect(bar).to_contain_text("Выбрано 1 из 4")
    assert run("fixture.lyricPick.picked") == [2]
    assert run("fixture.lyricPick.hint === null")
    page.keyboard.press("Escape")
    expect(bar).to_be_hidden()
    row(3).click(button="right")
    expect(menu).to_be_visible()
    page.keyboard.press("Escape")
    expect(menu).to_be_hidden()
    start_card()
    expect(bar).to_contain_text("Выбрано 0 из 4")
    row(0).click()
    # A replacement text invalidates both selection and old card.
    run("fixture.lyrics.data = {...fixture.lyrics.data, isSynced: false}")
    expect(bar).to_be_hidden()
    assert run("fixture.lyricPick.picked.length === 0")
    row(1).click(button="right")
    card_button.click()
    expect(bar).to_contain_text("Выбрано 1 из 4")
    row(0).click()
    assert run("fixture.lyricPick.picked") == [0, 1]
    make.click()
    expect(dialog).to_be_visible()
    # Track can change before the lyrics-store callback catches up.
    run("window.oldTrack = fixture.player.current; fixture.player.tracks = [{...oldTrack, ref:'sc:43'}]")
    expect(dialog).to_be_hidden()
    assert run("fixture.lyrics.ref === 'sc:42' && fixture.lyrics.data !== null")
    run("fixture.player.tracks = [oldTrack]; fixture.lyrics.data = null; fixture.lyrics.status = 'none'")
    expect(dialog).to_be_hidden()
    button.click()
    expect(menu.get_by_role("button", name="Найти текст заново")).to_be_visible()
    expect(card_button).to_have_count(0)
    assert not errors, errors
    browser.close()
    print("PASS: real FullPlayer card, cover-only, 1–4 sorted selection, blank/no-text, context hint, stale text, real feed/story PNG")
