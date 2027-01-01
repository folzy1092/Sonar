"""Actual FullPlayer gated clip text column and card, synthetic lines and no video."""
import os
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright


URL = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5173/tests/lyrics-menu/smoke.html")
parsed = urlsplit(URL)
assert parsed.hostname == "127.0.0.1" and not parsed.query
ORIGIN = f"{parsed.scheme}://{parsed.netloc}/"

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1322, "height": 761}, locale="ru-RU", reduced_motion="reduce")
    page.route("**/*", lambda route: route.continue_() if route.request.url.startswith((ORIGIN, "data:", "blob:")) else route.abort())
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(URL + "?card-clip")
    page.wait_for_function("fixture.settings.loaded")
    run = page.evaluate
    run("""() => {
      const { lyrics, player, calls, account } = fixture
      lyrics.data = { source: 'sonar', isSynced: true, lines: Array.from({ length: 6 }, (_, i) => ({
        text: i === 5 ? '  ' : 'Синтетическая строка ' + (i + 1),
        time: i * 2, duration: 2, isBackground: false
      })) }
      lyrics.status = 'ready'
      lyrics.setView('both')
      player.seek = ms => { calls.seek = ms }
      account.shareCode = async () => { throw Error('fixture: no network') }
    }""")
    # The test exposes only the not-found UI; the production release flag remains off.
    assert run("fixture.clips.released === false && fixture.clips.view.kind === 'none' && !fixture.clips.driving")
    expect(page.locator(".clip-body")).to_be_visible()
    column = page.locator(".clip-text .full")
    expect(column).to_have_count(0)
    trigger = page.get_by_role("button", name="Вид и текст", exact=True)
    menu = page.get_by_role("dialog", name="Вид и текст", exact=True)
    card_button = menu.get_by_role("button", name="Карточка со строками", exact=True)
    bar = page.locator(".clip-text .pickbar")
    make = bar.get_by_role("button", name="Сделать карточку", exact=True)
    row = lambda i: column.locator(f'[data-i="{i}"]')

    def start_card(context=False):
        if not context:
            trigger.click()
        expect(card_button).to_be_visible()
        card_button.press("Enter")
        expect(menu).to_be_hidden()
        expect(bar).to_be_visible()
        expect(column).to_have_attribute("data-lyric-card-selection-keys", "")
        assert run("fixture.lyricPick.hint === null")

    # The same action switches the compact clip view to the real full text column,
    # leaves the ordinary player view unchanged, and puts keyboard focus on a lyric.
    start_card()
    expect(row(0)).to_be_focused()
    expect(make).to_be_disabled()
    assert run("fixture.lyrics.view") == "both"
    row(5).press("Space")
    expect(bar).to_contain_text("Выбрано 0 из 4")
    assert row(5).get_attribute("aria-pressed") is None
    row(3).press("Space")
    expect(row(3)).to_have_attribute("aria-pressed", "true")
    for i in [1, 0, 2, 4, 5]:
        row(i).click()
    expect(bar).to_contain_text("Выбрано 4 из 4")
    assert run("fixture.lyricPick.picked") == [0, 1, 2, 3]
    row(2).press("Space")
    row(4).press("Space")
    assert run("fixture.lyricPick.picked") == [0, 1, 3, 4]
    assert run("fixture.calls.seek == null && fixture.calls.playToggle === 0")
    make.press("Space")
    dialog = page.get_by_role("dialog", name="Карточка со строками", exact=True)
    image = dialog.locator("img")
    expect(image).to_have_attribute("alt", " / ".join(f"Синтетическая строка {i}" for i in [1, 2, 4, 5]))
    page.wait_for_function("document.querySelector('.card .shot img')?.naturalWidth === 1080")
    assert image.evaluate("el => [el.naturalWidth, el.naturalHeight]") == [1080, 1350]
    dialog.get_by_role("button", name="Закрыть", exact=True).click()
    expect(dialog).to_be_hidden()
    assert column.get_attribute("data-lyric-card-selection-keys") is None

    # Right click on the real clip column carries the exact selected line; blank
    # context and closing a menu without choosing cannot carry a previous hint.
    row(2).click(button="right")
    start_card(context=True)
    expect(row(2)).to_be_focused()
    assert run("fixture.lyricPick.picked") == [2]
    page.keyboard.press("Escape")
    expect(bar).to_be_hidden()
    row(5).click(button="right")
    start_card(context=True)
    expect(bar).to_contain_text("Выбрано 0 из 4")
    page.keyboard.press("Escape")
    expect(bar).to_be_hidden()
    row(3).click(button="right")
    expect(menu).to_be_visible()
    page.keyboard.press("Escape")
    expect(menu).to_be_hidden()
    start_card()
    expect(bar).to_contain_text("Выбрано 0 из 4")

    # Plain text remains navigable and gets the same exact context and keyboard
    # selection; replacing the text clears the previous picker.
    run("fixture.lyrics.data = {...fixture.lyrics.data, isSynced: false}")
    expect(bar).to_be_hidden()
    assert row(1).evaluate("el => el.tagName") == "P"
    row(1).click(button="right")
    start_card(context=True)
    expect(row(1)).to_be_focused()
    assert run("fixture.lyricPick.picked") == [1]
    row(0).press("Space")
    assert run("fixture.lyricPick.picked") == [0, 1]
    assert row(5).evaluate("el => el.tagName") == "P"
    assert row(5).get_attribute("aria-pressed") is None
    assert run("fixture.calls.seek == null && fixture.calls.playToggle === 0 && !fixture.calls.clipSearch")
    expect(page.locator("iframe")).to_have_count(0)
    assert not errors, errors
    browser.close()
    print("PASS: real gated clip FullPlayer card, exact synced/plain context, keyboard and focus, 1–4, blank guard, PNG, no video/search/playback")
