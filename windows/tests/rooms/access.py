"""R5. Управление входом на настоящей странице, без сети и сохранения введённых значений."""
import os
from playwright.sync_api import expect, sync_playwright

url = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5271").rstrip("/") + "/tests/rooms/preview.html?navigation"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"),
                                 args=["--disable-gpu", "--no-proxy-server"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, locale="ru", reduced_motion="reduce")
    errors = []
    page.on("pageerror", lambda err: errors.append(str(err)))
    page.route("https://**", lambda route: route.abort())
    page.set_default_timeout(15000)
    run = page.evaluate

    def button(label):
        return page.get_by_role("button", name=label, exact=True)

    def start(options=""):
        page.goto(url + options, wait_until="domcontentloaded", timeout=30000)
        page.wait_for_function("!!window.fixture")
        run("""() => {
            const live = fixture.roomLive
            window.changes = []
            let state = {version:3, paused:false, password_required:false}
            live.access = async (id, patch) => {
                if (id !== 'test') throw Error('room id')
                if (!patch) return {...state}
                if (patch.version !== state.version) throw Error('version')
                state.version++
                if (window.stale) { window.stale = false; return null }
                if ('password' in patch) {
                    state.password_required = patch.password !== null
                    changes.push(state.password_required ? 'set' : 'remove')
                } else {
                    state.paused = patch.paused
                    changes.push(state.paused ? 'pause' : 'resume')
                }
                return {...state}
            }
        }""")

    start()
    run("""async () => {
        const {confirm} = await import('/src/lib/confirm.svelte.ts')
        const first = confirm.ask({title:'A', yes:'yes', no:'no'})
        await Promise.resolve()
        const previous = document.querySelector('.yes')
        if (!previous) throw Error('no original confirmation')
        const second = confirm.ask({title:'B', yes:'yes', no:'no', delay:3})
        await Promise.resolve()
        previous.click()
        if (confirm.current?.title !== 'B') throw Error('late answer affected B')
        confirm.answer(false)
        if (await first || await second) throw Error('unexpected confirmation')
    }""")
    expect(page.get_by_role('alertdialog')).to_have_count(0)
    run("snapshot({host:'me'})")
    expect(button("Установить пароль")).to_be_visible()
    expect(button("Исключить из комнаты")).to_have_count(0)
    start("&style=sonar")
    run("""() => {
        const live = fixture.roomLive
        const base = live.access
        live.access = async (...args) => ({...await base(...args), can_remove:true})
        live.removeMember = async (id, username, rev) => {
            if (id !== 'test' || username !== 'other' || rev !== live.room.rev) throw Error('stale')
            changes.push(username)
            snapshot({leader:'me', members:live.room.members.filter(m=>m.username !== username)})
        }
        snapshot({host:'me'})
    }""")
    remove = page.locator(".members").get_by_role("button", name="Исключить из комнаты", exact=True)
    remove.focus()
    page.keyboard.press("Enter")
    expect(page.get_by_text("Чтобы вернуться, @other понадобится новое приглашение")).to_be_visible()
    page.keyboard.press("Escape")
    expect(page.get_by_role("alertdialog")).to_have_count(0)
    assert run("changes") == []
    remove.click()
    run("async () => { const {account} = await import('/src/lib/account.svelte.ts'); account.sessionGeneration++ }")
    page.locator(".yes").click()
    expect(page.get_by_role("alertdialog")).to_have_count(0)
    assert run("changes") == []
    remove.click()
    page.locator(".yes").click()
    expect(remove).to_have_count(0)
    assert run("changes") == ["other"]
    print("ok removal, older server, keyboard, cancel, new session")
    start()
    field = page.locator('input[type="password"]')
    expect(page.locator(".access")).to_have_count(0)
    run("snapshot({host:'me'})")
    button("Установить пароль").click()
    expect(field).to_be_focused()
    field.fill("   ")
    expect(button("Сохранить")).to_be_disabled()
    field.fill("пример")
    run("snapshot({playing:false})")
    expect(field).to_have_value("пример")
    field.press("Enter")
    button("Сменить пароль").click()
    expect(field).to_have_value("")
    field.fill("пример 2")
    button("Сохранить").click()
    button("Убрать пароль").click()
    page.keyboard.press("Escape")
    expect(page.get_by_role("alertdialog")).to_have_count(0)
    assert run("changes") == ["set", "set"]
    button("Убрать пароль").click()
    page.locator(".yes").click()
    expect(page.get_by_role("alertdialog")).to_have_count(0)
    expect(button("Установить пароль")).to_be_visible()
    run("window.stale = true")
    button("Приостановить вход").click()
    button("Приостановить вход").click()
    button("Возобновить вход").click()
    assert run("changes") == ["set", "set", "remove", "pause", "resume"]
    button("Установить пароль").click()
    field.fill("пример")
    button("Сохранить").click()
    button("Убрать пароль").click()
    run("snapshot({host:'other'})")
    expect(page.locator(".access")).to_have_count(0)
    page.locator(".yes").click()
    assert run("changes.length") == 6
    print("ok host, confirmation, role change, stale state, pause and resume")

    start("&host")
    expect(page.get_by_text("Настройки входа недоступны")).to_be_visible()
    button("Повторить").click()
    expect(button("Установить пароль")).to_be_visible()
    run("snapshot({closed:true, playing:false})")
    expect(button("Создать комнату")).to_be_visible()
    run("""async () => {
        fixture.router.go("social", "room")
        const live = fixture.roomLive
        live.load = async () => {}
        live.enterWithPassword = async (id, value) => {
            if (id !== 'second' || value !== 'пример') throw Error('entry')
            live.busy = true
            await new Promise(resolve => window.finish = resolve)
            live.busy = false
        }
        await live.accept('first')
        live.onError('first', 'password_required')
    }""")
    expect(field).to_be_visible()
    expect(button("Создать комнату")).to_have_count(0)
    field.fill("тест")
    page.get_by_role("tab", name="Сообщения").click()
    expect(field).to_have_count(0)
    page.get_by_role("tab", name="Комната", exact=True).click()
    expect(field).to_have_value("")
    field.fill("тест")
    run("fixture.router.go('community')")
    button("Открыть комнату").click()
    expect(field).to_have_value("")
    field.fill("тест")
    run("async () => { const {account} = await import('/src/lib/account.svelte.ts'); account.sessionGeneration++ }")
    expect(field).to_have_value("")
    field.fill("тест")
    run("fixture.roomLive.entryId = 'second'")
    expect(field).to_have_value("")
    field.fill("пример")
    field.press("Enter")
    expect(field).to_have_value("")
    expect(field).to_be_disabled()
    expect(button("Отмена")).to_be_disabled()
    run("finish()")
    expect(field).to_be_enabled()
    expect(button("Войти")).to_be_disabled()
    page.keyboard.press("Escape")
    expect(button("Создать комнату")).to_be_visible()
    assert not errors, errors
    print("ok chat, community, session switch")
    print("ok unavailable, retry, invitation switch, clearing, busy and Escape")
    browser.close()
