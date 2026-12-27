"""Вопрос о подключении в собранном FAQ. Все запросы замкнуты на локальные ответы."""
import mimetypes
import os
import time
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

ROOT = Path(__file__).resolve().parents[1] / 'dist'
HOST = 'https://sonar.test'
MARKER = 'TEST_ONLY_IGNORED_VALUE'


def check(browser, lang):
    page = browser.new_page(viewport={'width': 320 if lang != 'en/' else 1280, 'height': 760}, reduced_motion='reduce')
    mode = 'ok'
    errors, logs, urls, checks = [], [], [], []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.on('console', lambda event: logs.append(event.text))

    def handle(route):
        req = route.request
        urls.append(req.url)
        url = urlsplit(req.url)
        if url.hostname != 'sonar.test':
            return route.abort()
        if url.path == '/api/status':
            checks.append(req)
            if mode == 'offline':
                return route.abort()
            if mode == 'error':
                return route.fulfill(status=503, json={'error': MARKER})
            return route.fulfill(json={
                'state': 'ok', 'checked_at': int(time.time() * 1000) - (1200000 if mode == 'old' else 0),
                'infra': [{'id': service, 'state': 'ok'} for service in ('api', 'bot')],
                'platforms': [{'id': service, 'state': mode if mode in ('degraded', 'down') else 'ok', 'detail': MARKER}
                              for service in ('soundcloud', 'youtube', 'yandex', 'spotify')], 'unused': MARKER,
            })
        if url.path.startswith('/api/'):
            return route.fulfill(json={})
        file = (ROOT / url.path.lstrip('/')).resolve()
        if file.is_dir():
            file /= 'index.html'
        if ROOT not in file.parents or not file.is_file():
            return route.fulfill(status=404)
        return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0])

    page.route('**/*', handle)
    entry = HOST + '/' + lang + 'faq/#connect'
    page.goto(entry)
    page.locator('[data-cookie-ok]').click()
    root = page.locator('[data-check]')
    messages = root.evaluate('e=>JSON.parse(e.dataset.messages)')
    launch = page.locator('[data-check-open]')
    close = page.locator('[data-check-close]')
    status = page.locator('[data-check-status]')
    back = page.locator('[data-check-back]')
    try:
        assert not checks
        launch.press('Enter')
        assert not checks
        expect(page.locator('#connect .qa__inner > p').first).to_be_hidden()
        cases = [('ok', 'yandex', 'login', 'code'), ('degraded', 'spotify', 'login', 'login'),
                 ('down', 'soundcloud', 'catalog', 'catalog'), ('old', 'youtube', 'play', 'play'),
                 ('error', 'spotify', 'catalog', 'catalog'), ('offline', 'spotify', 'login', 'login')]
        for mode, service, stage, answer in cases[:1 if lang else None]:
            page.locator(f'[data-check-service="{service}"]').press('Enter')
            expect(status).to_have_text(messages[mode if mode in ('ok', 'down', 'degraded') else 'none'])
            page.locator(f'[data-check-stage="{stage}"]').press('Enter')
            expect(page.locator(f'[data-check-answer="{answer}"]')).to_be_visible()
            expect(page.locator('[data-check-answer]:visible')).to_have_count(1)
            assert page.evaluate('document.documentElement.scrollWidth <= innerWidth')
            assert root.evaluate("e=>[...e.querySelectorAll('button')].every(b=>b.scrollWidth<=b.clientWidth+1)")
            expect(close).to_be_visible()
            back.press('Enter')
            expect(page.locator('[data-check-stages]')).to_be_visible()
            back.press('Enter')
            expect(page.locator('[data-check-choose]')).to_be_visible()
        close.press('Enter')
        expect(launch).to_be_focused()
        expect(page.locator('#connect .qa__inner > p').first).to_be_visible()
        assert page.url == entry and MARKER not in page.content()
        assert checks and all(r.method == 'GET' and r.url == HOST + '/api/status' and
                              not r.post_data and 'referer' not in r.headers for r in checks)
        assert not errors and MARKER not in ''.join(logs + urls)
    finally:
        page.close()


if __name__ == '__main__':
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
        for lang in ('', 'en/', 'de/', 'uk/', 'es/', 'pl/'):
            check(browser, lang)
        browser.close()
    print('FAQ: 6 languages, fresh/old/failed service status, four answers, return and keyboard OK')
