"""Синтетические пользователи и 401 в собранном кабинете. Все запросы замкнуты на локальные ответы."""
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright
from support_reply_race_smoke import ticket

ROOT = Path(os.getenv('SONAR_SITE_DIST', Path(__file__).resolve().parents[1] / 'dist')).resolve()
HOST = 'https://sonar.test'


def check(browser):
    user_id = 'one'
    expired = False
    sent = []
    details = []
    hold = None
    pending = []
    page = browser.new_page(viewport={'width': 390, 'height': 720}, reduced_motion='reduce')
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))

    def handle(route):
        url = urlsplit(route.request.url)
        if url.hostname != 'sonar.test':
            return route.abort()
        path = url.path
        if path.startswith('/api/web/'):
            if path == '/api/web/logout':
                return route.fulfill(status=204)
            if expired:
                return route.fulfill(status=401, json={'error': {'code': 'unauthorized'}})
            if path in ('/api/web/me', '/api/web/login', '/api/web/profile'):
                return route.fulfill(json={'user': {'username': 'same_name', 'id': user_id,
                                                   'display_name': 'Display-' + user_id},
                                           'api_key': {'key': 'dummy-' + user_id}})
            if path == '/api/web/devices':
                return route.fulfill(json=[])
            if path == hold:
                pending.append(route)
                return
            if path == '/api/web/support/tickets':
                if route.request.method == 'POST':
                    sent.append('ticket')
                return route.fulfill(json={'items': [ticket(1)]})
            if path == '/api/web/support/tickets/1':
                details.append(user_id)
                return route.fulfill(json=ticket(1))
            if path.endswith('/messages'):
                sent.append('reply')
            return route.fulfill(json={})
        if path.startswith('/api/'):
            return route.fulfill(json={})
        file = (ROOT / path.lstrip('/')).resolve()
        if file.is_dir():
            file /= 'index.html'
        if ROOT not in file.parents or not file.is_file():
            return route.fulfill(status=404)
        return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0])

    page.route('**/*', handle)
    page.goto(HOST + '/account/#support')
    page.locator('[data-cookie-ok]').click()
    page.locator('[data-sup-new]:visible').first.click()
    page.locator('[data-sup-kind="support"]').click()
    draft = page.locator('[data-sup-form] textarea')
    reply = page.locator('[data-sup-reply] textarea')
    code = page.locator('[name="log_code"]')
    draft.fill('Тестовый черновик')
    draft.evaluate("e=>e.setSelectionRange(5, 8)")
    code.fill('SN-7K4QX')
    page.locator('[data-sup-form] [name="platform"]').last.evaluate("e=>e.checked=true")
    page.locator('[name="old"]').evaluate("e=>e.value='synthetic'")
    page.locator('[data-sub-agree]').evaluate("e=>e.checked=true")
    page.locator('[data-key-toggle]').evaluate("e=>e.click()")
    page.evaluate("scrollTo({top:154,behavior:'instant'})")
    at = page.evaluate("scrollY")

    def expire():
        nonlocal expired
        expired = True
        page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        expect(page.locator('[data-view="login"]')).to_be_visible()
        assert 'Тестовый' not in page.evaluate("JSON.stringify([localStorage,sessionStorage,history.state,location.href])")
        expect(draft).to_have_value('')
        expect(reply).to_have_value('')
        expect(code).to_have_value('')
        expect(page.locator('[name="old"]')).to_have_value('')
        assert '#support/1' not in page.url
        expect(page.locator('[data-del-nick-label]')).to_have_text('')
        expect(page.locator('[data-sub-payto]')).to_have_text('')

    def signin():
        nonlocal expired
        expired = False
        page.locator('[data-login] [name="login"]').fill('test')
        page.locator('[data-login] [name="password"]').fill('synthetic')
        page.locator('[data-login-submit]').click()
        expect(page.locator('[data-view="app"]')).to_be_visible()

    def expire_during_restore(path):
        nonlocal hold
        hold = path
        with page.expect_request(lambda r: urlsplit(r.url).path == path):
            signin()
        expect(page.locator('[data-view="app"]')).to_be_visible()
        hold = None
        pending.pop().fulfill(status=401, json={'error': {'code': 'unauthorized'}})
        expect(page.locator('[data-view="login"]')).to_be_visible()
        expect(draft).to_have_value('')
        expect(reply).to_have_value('')

    try:
        expire()
        expire_during_restore('/api/web/support/tickets')
        signin()
        expect(draft).to_have_value('Тестовый черновик')
        assert draft.evaluate("e=>[e.selectionStart,e.selectionEnd]") == [5, 8]
        assert page.locator('[data-sup-form] [name="platform"]').last.is_checked()
        expect(code).to_have_value('')
        assert not page.locator('[data-sub-agree]').is_checked()
        page.wait_for_timeout(200)
        assert abs(page.evaluate('scrollY') - at) < 3
        page.evaluate("location.hash='support/1'")
        reply.fill('Тестовый ответ')
        expire()
        assert 'dummy-one' not in page.content()
        assert 'Display-one' not in page.content()
        expire_during_restore('/api/web/support/tickets/1')
        signin()
        expect(reply).to_have_value('Тестовый ответ')
        assert page.url.endswith('#support/1')
        expire()
        user_id = 'two'
        signin()
        expect(page.locator('[data-panel="profile"]')).to_be_visible()
        expect(page.locator('[data-name]')).to_have_text('Display-two')
        assert 'two' not in details
        assert '#support/1' not in page.url
        assert not sent and not errors
        expect(reply).to_have_value('')
        expect(draft).to_have_value('')
        page.evaluate("location.hash='support/1'")
        reply.fill('Тестовый текст второго владельца')
        count = len(details)
        user_id = 'three'
        page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        expect(page.locator('[data-name]')).to_have_text('Display-three')
        expect(page.locator('[data-panel="profile"]')).to_be_visible()
        assert len(details) == count
        expect(reply).to_have_value('')
        assert 'Display-two' not in page.content()
        assert not sent and not errors
        print('Session expired, second 401 during restoration, same account, same nickname with another ID, no automatic submission OK')
    finally:
        page.close()


if __name__ == '__main__':
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
        check(browser)
        browser.close()
