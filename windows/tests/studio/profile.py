"""ПК → тестовый мост Tauri → FastAPI с временной БД. Интернет и настоящие аккаунты не нужны."""
import json
import os
import sys
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

from fastapi.testclient import TestClient
from playwright.sync_api import expect, sync_playwright

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / 'server'))
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274').rstrip('/')
assert urlsplit(base).hostname in {'127.0.0.1', 'localhost', '::1'}
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)

with tempfile.TemporaryDirectory() as temp, sync_playwright() as pw:
    con = connect(':memory:')
    client = TestClient(create_app(con, Settings(data_dir=Path(temp))), base_url='http://testserver')
    session = client.post('/api/auth/register', json={'login': 'studio', 'password': 'test-only-local',
        'device': {'id': 'pc', 'name': 'PC', 'platform': 'windows'}}).json()['session']
    headers = {'Authorization': 'Bearer '+session}
    uid = con.execute("SELECT id FROM users WHERE username = 'studio'").fetchone()['id']

    def put(kind, key, value):
        con.execute('INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)',
                    (uid, kind, key, json.dumps(value)))

    put('setting', 'privacy.likes', 'friends')
    put('setting', 'privacy.playlists', 'nobody')
    put('playlist', 'one', {'name': 'hidden-list'})
    for i in range(1,11):
        ref = f'sc:{i}'
        put('like', ref, {'kind':'track', 'added_at': i, 'track':{'ref':ref,'artist':'Студия','title':f'Проба {i:02d}'}})

    def request(method, path):
        assert method == 'GET' and path.startswith('friends/preview/'), path
        r = client.get('/api/'+path, headers=headers)
        assert r.status_code == 200 and 'no-store' in r.headers['cache-control'], (path, r.status_code)
        assert 'hidden-list' not in r.text
        if path.endswith('guest'):
            assert 'likes' not in r.json() and 'Проба' not in r.text
        return r.json()

    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(reduced_motion='reduce', viewport={'width':1280, 'height':900})
    page.expose_function('testProfile', request)
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda e: (errors.append(str(e)), print(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/profile.html', wait_until='commit')
    page.wait_for_function('!!window.check',timeout=60000)
    main = page.locator('main')
    group = page.get_by_role('radio')
    try:
        expect(group).to_have_count(3)
        expect(main.locator('article.profile')).to_be_visible()
        expect(main).not_to_contain_text('Проба')
        page.screenshot(path=out/'guest.png')
        group.first.focus()
        page.keyboard.press('ArrowRight')
        expect(group.nth(1)).to_be_focused()
        expect(main).to_contain_text('Проба 10')
        expect(main).not_to_contain_text('Проба 01')
        main.locator('button.more').click()
        expect(main).to_contain_text('Проба 01')
        assert page.evaluate("check.calls.at(-1)") == 'friends/preview/friend/likes?after=8'
        page.screenshot(path=out/'friend.png',full_page=True)
        group.nth(2).click()
        blocked = 'Профиль не виден из заблокированного аккаунта'
        expect(main).to_contain_text(blocked)
        expect(main.locator('article.profile')).to_have_count(0)
        page.screenshot(path=out/'blocked.png')
        page.evaluate('check.pause()')
        group.nth(1).click()
        page.wait_for_function('check.paused()')
        expect(main).to_contain_text('Загрузка')
        group.nth(2).click()
        expect(main).to_contain_text(blocked)
        page.evaluate('check.release()')
        page.evaluate('new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))')
        expect(main).not_to_contain_text('Проба')
        page.evaluate('check.fail(true)')
        group.first.click()
        expect(main).to_contain_text('Не удалось получить профиль')
        page.evaluate('check.fail(false)')
        page.get_by_role('button',name='Повторить').click()
        expect(main.locator('article.profile')).to_be_visible()
        page.evaluate('check.offline(true)')
        expect(main).to_contain_text('Для предпросмотра нужен интернет')
        n = page.evaluate('check.calls.length')
        group.nth(1).click()
        assert page.evaluate('check.calls.length') == n
        page.evaluate('check.offline(false)')
        expect(main).to_contain_text('Проба')
        page.evaluate('check.enter(false)')
        expect(main).to_contain_text('Войди в аккаунт')
        expect(main).not_to_contain_text('Проба')
        put('setting', 'privacy.likes', 'nobody')
        page.evaluate('check.enter(true)')
        expect(main.locator('article.profile')).to_be_visible()
        expect(main).not_to_contain_text('Проба')
        group.nth(2).click()
        expect(main).to_contain_text(blocked)
        print(page.evaluate('check.calls'))
        for lang in ('ru','en','uk','de','es','pl'):
            for w, size in ((320,32),(360,16),(1240,20)):
                page.set_viewport_size({'width':w,'height':920})
                page.evaluate('([l,s])=>check.lang(l,s)', [lang,size])
                page.screenshot(path=out/f'{lang}-{w}.png',full_page=True)
                assert main.evaluate('el=>el.scrollWidth<=el.clientWidth+1'), (lang,w)
            print(lang, group.last.inner_text())
        assert not errors, errors
    except Exception:
        page.screenshot(path=out/'failed.png',full_page=True)
        print(main.inner_text()[:500],page.evaluate('check.calls'))
        raise
    finally:
        browser.close()
        client.close()
        con.close()
