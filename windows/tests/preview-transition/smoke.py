"""Run against Vite. Two 30-second local audio streams, no live account."""
import os
from playwright.sync_api import sync_playwright

origin = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),
                                 args=['--autoplay-policy=no-user-gesture-required', '--mute-audio'])
    pages = []
    for full in (False, True):
        page = browser.new_page()
        page.route('https://**', lambda route: route.abort())
        page.on('pageerror', lambda e: print(e.name, e.message[:100], flush=True))
        page.goto(origin + '/tests/preview-transition/fixture.html' + ('?full' if full else ''), wait_until='domcontentloaded')
        page.wait_for_function('window.trace?.started && player.playing', timeout=15000)
        pages.append(page)
    for full, page in enumerate(pages):
        page.wait_for_function('trace.end && player.playing && player.audio.duration > 30', timeout=60000)
        data = page.evaluate('({...trace, pos:player.pos, at:player.audio.currentTime, duration:player.audio.duration})')
        samples = data.pop('seconds')
        print('Filter ym → sc, expected 180, actual 30, first/last sample', samples[0], samples[-1], data)
        assert samples[0][0] < 15 and samples[-1][0] >= 23
        assert all(pos == 0 and paused and gain == 0 for _, pos, ready, paused, gain in samples)
        assert data['plans'] == data['overlap'] == data['bStarts'] == 0
        assert data['end'] == 30 and data['retries'] == 1
        assert data['advance'] == data['pos'] == 1 - full
        if full:
            assert data['duration'] == 180 and data['at'] >= 30
        else:
            assert data['duration'] == 90 and data['reason'] == 'ended'
    browser.close()
