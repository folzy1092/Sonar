"""Vite на loopback, затем python tests/studio/sync.py /tmp/sync. Только синтетический IPC."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274").rstrip("/")
assert urlsplit(base).hostname in {"127.0.0.1", "localhost", "::1"}
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
titles = {
    "de": "Synchronisieren", "uk": "Синхронізувати", "es": "Sincronizar",
    "pl": "Synchronizuj", "en": "Sync", "ru": "Синхронизировать",
}
first = "v2-0000000000000001"
active = "v2-0000000000000003"

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(timezone_id="UTC", reduced_motion="reduce")
    page.set_default_timeout(20000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print(e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base + "/", "data:", "blob:")) else r.abort())
    page.goto(base + "/tests/studio/sync.html", wait_until="domcontentloaded")
    main = page.locator("main")
    rows = main.locator(".category")
    buttons = main.get_by_role("button")
    notice = page.get_by_role("status")
    run = page.evaluate

    def button(name):
        return main.get_by_role("button", name=name, exact=True)

    def capture(name):
        run("audit.settle()")
        assert run("""() => document.body.scrollWidth <= innerWidth &&
          [...document.querySelectorAll('main section, main small, main button, .category > *')].every(el => {
            const r = el.getBoundingClientRect()
            return r.left >= 0 && r.right <= innerWidth && r.bottom <= innerHeight &&
              r.width > 0 && r.height > 0 && el.scrollWidth <= el.clientWidth + 1
          })"""), name
        assert not run("""() => /PRIVATE-FIXTURE|v2-[0-9a-f]+/.test(document.querySelector('main').innerHTML)""")
        page.screenshot(path=out / (name + ".png"), animations="disabled")

    def message(text):
        expect(notice).to_have_text(text)
        run("audit.clear()")
        expect(notice).to_have_count(0)

    expect(rows).to_have_count(3, timeout=30000)
    for width, height in [(1280, 720), (360, 760)]:
        page.set_viewport_size({"width": width, "height": height})
        for lang, title in titles.items():
            run("p => audit.language(...p)", [lang, 19 if width == 360 else 16])
            expect(button(title)).to_be_enabled()
            expect(main.locator(".set-text b")).to_have_text(title)
            expect(buttons).to_have_count(4)
            assert run("""l => {
              const time = new Intl.DateTimeFormat(l, {dateStyle:'medium', timeStyle:'short'}).format(audit.status.lastSuccessMs)
              return document.querySelector('.set-text').textContent.includes(time) &&
                document.querySelector('.category b').textContent === (12345).toLocaleString(l) &&
                [...document.querySelectorAll('button')].every(b => b.title && b.title === b.getAttribute('aria-label'))
            }""", lang), lang
            capture(f"{lang}-{width}")
    assert run("audit.calls.length") == 0
    expect(main.get_by_role("group", name="Ожидают синхронизации")).to_be_visible()
    assert rows.locator("b").all_text_contents()[1:] == ["32", "7"]

    # Локальный статус и дата остаются, все четыре кнопки обмена недоступны.
    run("audit.offline(true)")
    expect(main).to_contain_text("Выйди из офлайн-режима для синхронизации")
    expect(main.locator("button:disabled")).to_have_count(4)
    run("document.querySelectorAll('button').forEach(b => b.click())")
    assert run("audit.calls.length") == 0
    capture("offline")
    run("audit.offline(false)")

    # Адресный повтор с клавиатуры, занятость и повторный клик.
    retry = button("Повторить синхронизацию медиатеки")
    run("""() => {
      audit.hold = 'sync_now'
      audit.next = {change:{library:0}, report:{pushed:12345, more:true}}
    }""")
    retry.press("Enter")
    expect(retry).to_have_attribute("aria-busy", "true")
    expect(main.locator("button:disabled")).to_have_count(4)
    run("document.querySelectorAll('button').forEach(b => b.click())")
    assert run("audit.calls") == [{"only": "library", "session": first}]
    run("audit.release()")
    expect(retry).to_have_count(0)
    expect(rows).to_have_count(2)
    message("Остались изменения на сервере")

    run("audit.next = {change:{plays:0}, report:{plays:30, unconfirmed:2}}")
    button("Повторить синхронизацию прослушиваний").click()
    expect(rows).to_have_count(1)
    expect(notice).to_have_text("Не все изменения удалось подтвердить")
    capture("unconfirmed")
    message("Не все изменения удалось подтвердить")
    run("audit.next = {change:{images:3}, report:{pulled:4, remaining:3}}")
    button("Повторить загрузку изображений").click()
    expect(rows.locator("b")).to_have_text("3")
    message("Часть изменений ещё ждёт синхронизации")

    # Общий обмен без only. Из текста исключения в интерфейс ничего не попадает.
    sync = button(titles["ru"])
    run("audit.next = {fail:true}")
    sync.click()
    message("Не удалось синхронизировать. Попробуй ещё раз.")
    run("audit.next = {change:{images:0}, report:{pulled:3}}")
    sync.click()
    message("Синхронизация завершена")
    expect(main.get_by_role("group")).to_have_count(0)
    assert run("audit.calls") == [
        {"only": "library", "session": first}, {"only": "plays", "session": first},
        {"only": "images", "session": first}, {"session": first}, {"session": first},
    ], run("audit.calls")

    # Ответ старого чтения не возвращает в окно прежнюю очередь после A → B → A.
    run("() => { audit.status.plays = 987; audit.hold = 'sync_status'; audit.refresh() }")
    page.wait_for_function("!!audit.release")
    run("audit.owner({state:'other_owner', session:'v2-0000000000000002'})")
    expect(main).to_contain_text("Для синхронизации войди в аккаунт, которому принадлежит эта медиатека.")
    expect(sync).to_be_disabled()
    expect(rows).to_have_count(0)
    capture("other-owner")
    run("s => audit.owner({state:'ready', session:s, images:8})", active)
    expect(rows.locator("b")).to_have_text("8")
    run("() => { audit.release(); return audit.settle() }")
    expect(rows.locator("b")).to_have_text("8")
    expect(main).to_contain_text("Дата последней синхронизации неизвестна")

    # Завершение запроса после выхода не показывает результат над следующим входом.
    run("() => { audit.hold = 'sync_now'; audit.next = {report:{unconfirmed:1}} }")
    button("Повторить загрузку изображений").click()
    page.wait_for_function("!!audit.release")
    assert run("audit.calls.at(-1)") == {"only": "images", "session": active}
    run("audit.owner({state:'guest'})")
    expect(sync).to_be_disabled()
    expect(rows).to_have_count(0)
    run("audit.owner({state:'unavailable', session:'v2-0000000000000005'})")
    check = button("Проверить состояние синхронизации")
    expect(check).to_be_enabled()
    run("() => { audit.release(); return audit.settle() }")
    expect(notice).to_have_count(0)
    run("audit.status.state = 'ready'")
    check.click()
    expect(sync).to_be_enabled()
    assert run("audit.calls.length") == 6
    assert not errors, errors
    print("OK SyncRow, 6 языков × 2 ширины, офлайн, три адресных и общий повтор, частичный ответ, A → B → A, выход")
    browser.close()
