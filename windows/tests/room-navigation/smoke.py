"""Community, active room, confirmation and server replies. No Sonar account required."""
import os
from playwright.sync_api import sync_playwright, expect

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(locale='ru-RU', viewport={'width': 1100, 'height': 800})
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.set_default_timeout(5000)
    page.goto(os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5146/tests/room-navigation/fixture.html'), timeout=30000)
    def button(name):
        return page.get_by_role('button', name=name, exact=True)

    create = button('Создать комнату')
    end = page.locator('.room').get_by_role('button', name='Завершить для всех')
    dialog = page.get_by_role('alertdialog')
    expect(create).to_be_enabled()
    create.evaluate('(b) => { b.click(); b.click() }')
    expect(end).to_be_visible()
    button('Сообщество').click()
    button('Открыть комнату · 1/5').click()
    assert page.evaluate('fixture.created') == 1
    end.click()
    expect(dialog).to_be_visible()
    page.keyboard.press('Escape')
    expect(page.locator('[role="alertdialog"]')).to_have_count(0)
    assert page.evaluate('fixture.sent.filter(m => m.op).length') == 0
    for event in ['reject', 'close']:
        end.click()
        dialog.get_by_role('button', name='Завершить для всех').click()
        expect(end).to_be_disabled()
        expect(page.locator('[role="alertdialog"]')).to_have_count(0)
        page.evaluate('fixture.' + event + '()')
        if event == 'reject':
            expect(end).to_be_enabled()
    expect(create).to_be_enabled()
    assert page.evaluate('fixture.sent.filter(m => m.op?.type === "close").length') == 2
    page.evaluate('fixture.router.back()')
    assert page.evaluate('fixture.router.page') == 'home'
    page.evaluate('fixture.router.forward()')
    expect(create).to_be_enabled()
    create.click()
    expect(end).to_be_visible()
    page.evaluate("fixture.router.go('search', 'test')")
    page.evaluate('fixture.close()')
    expect(page.locator('main')).to_have_text('search:test')
    page.evaluate('fixture.router.back()')
    expect(create).to_be_enabled()
    page.set_viewport_size({'width': 740, 'height': 780})
    page.evaluate("document.documentElement.style.setProperty('--fs', '1.5')")
    page.evaluate('fixture.invite()')
    button('Не сейчас').click()
    expect(button('Войти')).to_have_count(0)
    for event in ['denied', 'joined']:
        page.evaluate('fixture.invite()')
        expect(button('Войти')).to_be_enabled()
        assert page.locator('.bar').evaluate('el => el.scrollWidth <= el.clientWidth')
        button('Войти').click()
        expect(create).to_be_disabled()
        page.evaluate('fixture.' + event + '()')
        if event == 'denied':
            expect(create).to_be_enabled()
    button('Выйти из комнаты').click()
    expect(button('Выйти из комнаты')).to_be_disabled()
    page.evaluate('fixture.left()')
    expect(create).to_be_enabled()
    assert page.evaluate('fixture.created') == 2
    assert not errors, errors
    print('Room navigation passed')
    browser.close()
