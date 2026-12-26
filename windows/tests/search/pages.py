"""R7. Настоящая страница поиска на синтетических страницах, без сети."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5287").rstrip("/") + "/tests/search/preview.html"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--disable-gpu", "--no-proxy-server"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru", reduced_motion="reduce")
    errors = []
    page.on("pageerror", lambda err: (errors.append(str(err)), print(err)))
    page.route("https://**", lambda route: route.abort())
    page.goto(url, wait_until="domcontentloaded", timeout=60000)
    page.wait_for_function("!!window.fixture", timeout=60000)
    run = page.evaluate

    def button(label):
        return page.get_by_role("button", name=label, exact=True)

    def load_by_keyboard(label):
        # Фокус Playwright с прокруткой может параллельно запустить автоподгрузку.
        control = button(label)
        control.evaluate("node => node.focus({preventScroll:true})")
        expect(control).to_be_focused()
        page.keyboard.press("Enter")

    run("fixture.search.query = 'onda andar'")
    button("Треки").click()
    for i in [30, 60, 90]:
        expect(page.get_by_text(f"onda andar {i}", exact=True)).to_have_count(1)
        load_by_keyboard("Показать ещё")
    expect(page.get_by_text("onda andar 87", exact=True)).to_have_count(1)
    expect(page.get_by_text("onda andar 120", exact=True)).to_have_count(1)
    expect(button("Показать ещё")).to_have_count(0)
    run("fixture.back()")
    expect(page.get_by_text("onda andar 87", exact=True)).to_have_count(1)
    button("Артисты").click()
    expect(page.get_by_text("onda andar", exact=True)).to_have_count(2)
    for n in [24, 35]:
        if run("document.querySelectorAll('.tile').length") < n:
            load_by_keyboard("Показать ещё")
        expect(page.get_by_text(f"Artist {n}", exact=True)).to_have_count(1)
    assert run("fixture.calls.filter(c=>c[1]==='tracks').map(c=>c[2])") == [0,30,60,90]
    print("ok 87/120, 24/35, same names, keyboard, remount")
    button("Все").click()
    run("fixture.search.query = 'ошибка'")
    expect(button("Повторить")).to_be_visible()
    expect(page.get_by_text("Artist 3", exact=True)).to_have_count(1)
    button("Повторить").press("Enter")
    expect(page.get_by_text("ошибка 1", exact=True)).to_have_count(1)
    run("fixture.search.query = 'старый'")
    page.wait_for_function("!!window.release")
    run("fixture.search.query = ''; window.release()")
    expect(page.get_by_text("Что включить?", exact=True)).to_be_visible()
    run("fixture.search.source = 'all'; fixture.search.query = 'cachalot'")
    expect(page.get_by_text("3 источника", exact=True)).to_have_count(1)
    expect(page.get_by_text("cachalot #2016", exact=True)).to_have_count(1)
    page.locator(".variants button").first.click()
    expect(page.get_by_role("option")).to_have_count(3)
    page.get_by_role("option").nth(1).click()
    expect(page.get_by_text("cachalot 1", exact=True)).to_have_count(1)
    print("ok source choice and #2016")
    run("fixture.search.query = 'поиск'")
    button("Треки").click()
    expect(page.locator('.degraded button')).to_have_count(3, timeout=15000)
    print(page.locator('.degraded button').all_text_contents())
    for name in ['SoundCloud', 'Яндекс Музыка', 'Spotify']:
        load_by_keyboard("Показать ещё · " + name)
    page.wait_for_function("fixture.calls.filter(c=>c[0]==='поиск' && c[1]==='tracks' && c[2]===30).length === 3")
    button("Артисты").click()
    expect(page.locator('.degraded button')).to_have_count(3, timeout=15000)
    print(page.locator('.degraded button').all_text_contents())
    for name in ['SoundCloud', 'Яндекс Музыка', 'Spotify']:
        load_by_keyboard("Показать ещё · " + name)
    page.wait_for_function("fixture.calls.filter(c=>c[0]==='поиск' && c[1]==='artists' && c[2]===12).length === 3")
    calls = run("fixture.calls.filter(c=>c[0]==='поиск')")
    for src in ['sc', 'ym', 'sp']:
        for kind, cursor in [('tracks',30), ('artists',12)]:
            assert [c[2] for c in calls if c[1] == kind and c[3] == src][:2] == [0,cursor]
    assert sorted(c[2] for c in calls if c[1] == 'yt') == ['legacy-more', 'legacy-tracks']
    print("ok independent sc, ym, sp cursors and single yt requests")
    run("fixture.search.source = 'sc'; fixture.search.query = 'scroll'")
    button("Треки").click()
    expect(page.get_by_text("scroll 30", exact=True)).to_have_count(1)
    button("Показать ещё").scroll_into_view_if_needed()
    expect(page.get_by_text("scroll 60", exact=True)).to_have_count(1)
    assert run("fixture.calls.filter(c=>c[0]==='scroll' && c[1]==='tracks').map(c=>c[2])") == [0, 30]
    print("ok automatic loading on scroll")
    run("fixture.offline.on = true; fixture.search.query = 'офлайн'")
    page.wait_for_timeout(1500)
    assert not run("fixture.calls.some(c=>c[0]==='офлайн') || fixture.written.includes('старый')")
    assert not errors, errors
    print("ok independent artists, retry, clear, delayed history, offline")
    browser.close()
