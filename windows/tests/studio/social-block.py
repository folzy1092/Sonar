"""R06. Два окна с настоящими компонентами и FastAPI. Вместо Tauri — локальный мост к TestClient."""
import os
import sys
import tempfile
from contextlib import ExitStack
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
with tempfile.TemporaryDirectory() as temp, sync_playwright() as pw, ExitStack() as stack:
    con = connect(':memory:')
    client = stack.enter_context(TestClient(create_app(con, Settings(data_dir=Path(temp))), base_url='http://testserver'))
    headers = {}
    names = ('hoster', 'listener')
    for name in names:
        session = client.post('/api/auth/register', json={
            'login': name, 'password': 'test-only-local',
            'device': {'id': name, 'name': 'PC', 'platform': 'windows'}}).json()['session']
        headers[name] = {'Authorization': 'Bearer ' + session}

    def post(who, path, **body):
        r = client.post('/api/' + path, headers=headers[who], json=body)
        assert r.is_success, (path, r.status_code)
        return r.json() if r.content else None

    rid = post('hoster', 'friends/requests', username='listener')['request_id']
    post('listener', f'friends/requests/{rid}/accept')
    tid = post('listener', 'dm/threads', username='hoster')['id']
    post('listener', f'dm/threads/{tid}/messages', text='Открытый диалог')
    post('hoster', 'suggestions', to='listener', track={'ref': 'sc:1', 'artist': 'Test', 'title': 'R06', 'cover_url': None})
    room = post('hoster', 'rooms', invite=['listener'])['id']
    sockets = {}
    for name in reversed(names):
        ws = stack.enter_context(client.websocket_connect('/api/live', headers=headers[name]))
        sockets[name] = ws
        assert ws.receive_json()['type'] == 'hello'
        ws.send_json({'type': 'room.join', 'room': room, 'transport_version': 2})
        assert len(ws.receive_json()['room']['members']) == 2

    def bridge(who):
        def request(method, path, body):
            assert method == 'GET' or (method == 'POST' and path in ('users/listener/block', f'dm/threads/{tid}/read')), path
            r = client.request(method, '/api/' + path, headers=headers[who], json=body)
            return {'status': r.status_code, 'value': r.json() if r.content else None}
        return request

    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    pages, errors = {}, []
    try:
        for who in names:
            p = pages[who] = browser.new_page(reduced_motion='reduce', viewport={'width': 1280, 'height': 720})
            p.set_default_timeout(15000)
            p.expose_function('requestFixture', bridge(who))
            p.on('pageerror', lambda e: (errors.append(str(e)), print(str(e)[:220], flush=True)))
            p.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
            p.goto(base + '/tests/studio/social-block.html?' + who, wait_until='commit')
            p.wait_for_function('!!window.check', timeout=60000)
            p.wait_for_function('check.state().chats === 1 && check.state().members.length === 2 && check.state().contacts === 1')
            expect(p.locator('main')).to_contain_text('Открытый диалог')
            p.screenshot(path=out / f'{who}-before.png')
        guest = pages['listener']
        guest.wait_for_function('check.state().inbox === 1')
        for who, p in pages.items():
            p.evaluate('check.search()')
            p.locator('aside input').fill('listener' if who == 'hoster' else 'hoster')
            p.wait_for_function('check.pending()')
        pages['hoster'].evaluate("check.block('listener')")
        for who, ws in sockets.items():
            ws.send_json({'type': 'ping', 't0': 66})
            seen = []
            while True:
                event = ws.receive_json()
                if event['type'] == 'pong':
                    break
                seen.append(event['type'])
                pages[who].evaluate('event => check.receive(event)', event)
            assert 'room.state' in seen and 'social.changed' in seen, seen
        for who, p in pages.items():
            p.wait_for_function('''() => {
              const s = check.state()
              return !s.chats && !s.messages && !s.names.length && !s.inbox && !s.unread && s.contacts === 0
            }''')
            expect(p.locator('main')).not_to_contain_text('Открытый диалог')
            p.evaluate('check.room()')
            p.wait_for_function('n => check.state().members.length === n', arg=int(who == 'hoster'))
            p.screenshot(path=out / f'{who}-after.png')
            p.evaluate('check.release()')
            result = p.locator('aside ul.list').first
            if who == 'hoster':
                expect(result).to_contain_text('Разблокировать')
            else:
                expect(result).not_to_contain_text('hoster')
            expect(result).not_to_contain_text('Добавить')
            print(who, p.evaluate('check.state()'))
        assert not errors, errors[:3]
        print('R06: two clients, one room, one chat, server events and local block passed')
    finally:
        for who, p in pages.items():
            print(who, p.evaluate('window.check?.state()'))
        browser.close()
