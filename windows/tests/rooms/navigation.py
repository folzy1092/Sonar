"""R1. Изолированный пульт и подлинные страницы с тем же переключением по ключу, что в App."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5271").rstrip("/") + "/tests/rooms/preview.html?navigation"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"),
                                 args=["--disable-gpu", "--no-proxy-server"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru", reduced_motion="reduce")
    errors = []
    page.on("pageerror", lambda err: (errors.append(str(err)), print(err)))
    page.route("https://**", lambda route: route.abort())
    page.set_default_timeout(15000)
    page.set_default_navigation_timeout(30000)
    run = page.evaluate

    def open_room(query=""):
        page.goto(url + query, wait_until="domcontentloaded")
        page.wait_for_function("!!window.fixture")

    open_room("&dialog&host")
    field = page.locator(".composer textarea")
    field.fill("Текст до комнаты")
    page.locator(".composer .mini").click()
    scroll = page.locator(".feed .scroll")
    scroll.evaluate("el => el.scrollTop = 110")
    assert scroll.evaluate("el => el.scrollTop") == 110
    page.locator(".listen").click()
    close = page.get_by_role("button", name="Закрыть комнату", exact=True)
    close.click()
    page.keyboard.press("Escape")
    expect(page.get_by_role("alertdialog")).to_have_count(0)
    assert not run("fixture.commands.length")
    close.click()
    page.locator(".yes").click()
    assert run("fixture.commands.map(m=>m.op.type)") == ["close"]
    expect(close).to_be_visible()
    run("fixture.roomLive.onError('test','forbidden')")
    expect(close).to_be_enabled()
    close.click()
    page.locator(".yes").click()
    run("snapshot({closed:true, playing:false})")
    expect(field).to_have_value("Текст до комнаты")
    expect(field).to_be_focused()
    assert scroll.evaluate("el => el.scrollTop") == 110
    expect(page.locator(".chipatt")).to_have_count(1)
    run("fixture.router.back()")
    expect(page.locator("#outside")).to_have_text("home:")
    run("fixture.router.forward()")
    expect(field).to_have_value("Текст до комнаты")
    assert not run("fixture.router.canGoForward")
    print("ok dialog, draft, attachment, Escape, refusal, retry, history")
    open_room()
    run("fixture.router.go('search','текст')")
    run("snapshot({closed:true,playing:false})")
    expect(page.locator("#outside")).to_have_text("search:текст")
    run("fixture.router.back()")
    expect(page.locator("#outside")).to_have_text("home:")
    print("ok background close")
    open_room("&dialog")
    field.fill("Черновик гостя")
    scroll.evaluate("el => el.scrollTop = 160")
    page.get_by_role("tab", name="Комната", exact=True).click()
    leave = page.get_by_role("button", name="Выйти из комнаты", exact=True)
    leave.click()
    expect(leave).to_be_visible()
    run("fixture.roomLive.onError('test','forbidden')")
    expect(leave).to_be_enabled()
    leave.click()
    run("snapshot({members:fixture.roomLive.room.members.filter(m=>m.username!=='me')})")
    expect(field).to_have_value("Черновик гостя")
    assert scroll.evaluate("el => el.scrollTop") == 160
    print("ok guest exit waits for confirmation")
    open_room()
    run("snapshot({closed:true,playing:false})")
    expect(page.locator(".community")).to_be_visible()
    page.get_by_role("button", name="Создать комнату", exact=True).click()
    expect(page.locator(".room-start")).to_be_visible()
    page.keyboard.press("Escape")
    expect(page.locator(".room-start")).to_have_count(0)
    assert not run("fixture.posts.length")
    print("ok community, no automatic creation")
    assert not errors, errors
    browser.close()
