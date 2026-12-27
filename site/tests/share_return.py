"""TRIAL18. После сборки Astro запустить с PYTHONPATH=server, FastAPI и Playwright.
Только временная БД и встроенный TestClient. Системный обработчик ссылок заменён наблюдателем.
"""
import os
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

from fastapi.testclient import TestClient
from playwright.sync_api import expect, sync_playwright
from sonar import db
from sonar.config import Settings
from sonar.web import create_app

SITE = Path(__file__).resolve().parents[1] / 'dist'
HOST = 'https://sonar.test'
title = 'Synthetic private after revoke'
song = 'Track before revoke'


def run(browser, api, prefix, width, deliver=None):
    device = {"id": "desktop", "name": "Test", "platform": "windows"}
    user = dict(login=f'mira{width}', password='example-only', device=device)
    session = api.post('/api/auth/register', json=user).json()['session']
    headers = {'Authorization': 'Bearer ' + session}
    source = dict(kind="playlist", name=title, source="pl:example",
                  tracks=[dict(ref="sc:123", artist="Test", title=song, duration_ms=142000)])
    code = api.post('/api/share', headers=headers, json=source).json()['code']
    path = f'/p/{code}'
    link = f'/t/{code}/sc:123'
    for part, label in [(path, title), (link, song)]:
        html = api.get(prefix + part)
        assert html.status_code == 200 and label in html.text and 'no-store' in html.headers['cache-control']
        for lang in ['', '/en', '/de', '/pl', '/uk', '/es']:
            assert f'href="{lang}{part}"' in html.text, (part, lang, 'SSR')
    context = browser.new_context(viewport={'width':width,'height':850}, reduced_motion='reduce',
                                  user_agent='Mozilla/5.0 (Linux; Android 15)')
    launches, errors = [], []

    def answer(route):
        request = route.request
        url = urlsplit(request.url)
        if url.hostname != 'sonar.test' or request.method not in ('GET','HEAD'):
            return route.abort()
        response = api.request(request.method, url.path, follow_redirects=False)
        if request.is_navigation_request():
            print("page", url.path, response.status_code, flush=True)
        hdr = {k:v for k,v in response.headers.items() if k in ('cache-control','content-type','location')}
        route.fulfill(status=response.status_code, headers=hdr, body=response.content)

    context.route('**/*', answer)
    context.expose_function('observeApp', lambda href: launches.append(href))
    context.add_init_script("""document.addEventListener('click',event=>{
      const link=event.target.closest('[data-open]')
      if(link){event.preventDefault(); window.observeApp(link.href)}
    },true)""")
    page = context.new_page()
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.set_default_timeout(15000)
    page.goto(HOST + prefix + path)
    expect(page.locator('[data-title]')).to_have_text(title)
    assert not launches
    if page.locator('[data-cookie-ok]').is_visible():
        page.locator('[data-cookie-ok]').click()
    button = page.locator('[data-open]')
    button.press('Enter')
    expect(page.locator('[data-rows] a')).to_have_count(1)
    assert launches == ['sonar://playlist/' + code] and page.url == HOST + prefix + path
    if deliver:
        deliver(launches[0], installed=False)
    # Нативное приложение отсутствует. Доступное действие в браузере ведёт на публичную строку.
    with page.expect_navigation(url=HOST + prefix + link, wait_until='domcontentloaded'):
        page.locator('[data-rows] a').first.click()
    expect(page).to_have_url(HOST + prefix + link)
    page.go_back()
    expect(page.locator('[data-title]')).to_have_text(title)
    # Повторный явный вызов. По умолчанию только наблюдаем, на стенде ставим временный клиент.
    button.press('Enter')
    expect(button).to_have_attribute('href','sonar://playlist/' + code)
    assert launches == ['sonar://playlist/' + code] * 2
    if deliver:
        deliver(launches[1], installed=True)
    lang = page.locator('[data-lang-link="de"]').first
    expect(lang).to_have_attribute('href', '/de' + path)
    page.locator('[data-lang-switch] button').first.click()
    lang.click()
    expect(page).to_have_url(HOST + '/de' + path)
    expect(page.locator('[data-title]')).to_have_text(title)
    assert api.delete('/api/share' + path, headers=headers, params={'reason':'closed'}).status_code == 200
    page.go_back()
    expect(page.locator('[data-denied="closed"]')).to_be_visible()
    assert title not in page.content() and song not in page.content()
    assert not page.locator('[data-open][href]').count()
    for part in [path, link]:
        html = api.get('/de' + part)
        assert html.status_code in (403,404) and title not in html.text and song not in html.text
    assert not errors and len(launches) == 2, (errors, launches)
    context.close()
    print('TRIAL18', width, 'SSR, language, back, explicit URL, revoke')


def main(deliver=None):
    with tempfile.TemporaryDirectory() as temp, sync_playwright() as pw:
        con = db.connect(':memory:')
        app = create_app(con, Settings(data_dir=Path(temp)), site=SITE)
        api = TestClient(app, base_url=HOST)
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
        try:
            for prefix, width in [('/en', 375), ('', 1280)]:
                run(browser, api, prefix, width, deliver)
        finally:
            browser.close()
            con.close()


if __name__ == '__main__':
    main()
