"""After npm run build, verify the actual V1 download and the local-only link boundary."""
import mimetypes
import os
from pathlib import Path
from urllib.parse import unquote, urlparse

from playwright.sync_api import expect, sync_playwright

DIST = (Path(__file__).resolve().parents[1] / 'dist').resolve()
PAGE = 'https://sonar.test/settings-share/#'
PRESET = 'v1.android.mode=fresh~discovery=medium~language=ru~genre=rap~pitchLinked=off'
FULL = '["sonarprefs",2,"windows",[["appearance.mode","dark"]]]'


def test_local_download():
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), headless=True)
        context = browser.new_context(viewport={'width': 390, 'height': 844}, service_workers='block')
        unexpected = []

        def serve(route):
            request = route.request
            u = urlparse(request.url)
            # Inspect all requests, including navigation, headers and bodies, before serving local files.
            wire = unquote(request.url + str(request.all_headers()) + (request.post_data or ''))
            if (u.netloc != 'sonar.test' or request.method != 'GET' or u.path.startswith('/api/')
                    or any(word in wire for word in ('pitchLinked', 'sonarprefs', 'appearance.mode', 'v1.android'))):
                unexpected.append((request.method, u.netloc, u.path))
                return route.abort()
            f = (DIST / u.path.lstrip('/')).resolve()
            if f.is_dir():
                f /= 'index.html'
            if DIST not in f.parents or not f.is_file():
                return route.fulfill(status=404, body='')
            route.fulfill(path=f, content_type=mimetypes.guess_type(str(f))[0] or 'application/octet-stream')

        def block_socket(socket):
            unexpected.append('websocket')
            socket.close()

        context.route('**/*', serve)
        context.route_web_socket('**/*', block_socket)
        page = context.new_page()
        page.on('pageerror', lambda error: unexpected.append(str(error)))
        page.goto(PAGE + PRESET)
        expect(page.locator('meta[name=referrer]')).to_have_attribute('content', 'no-referrer')
        save = page.locator('[data-file]')
        open_app = page.locator('[data-open]')
        expect(open_app).to_have_attribute('href', 'sonar://settings/' + PRESET)
        page.locator('[data-cookie-ok]').click()
        with page.expect_download() as event:
            save.click()
        download = event.value
        assert download.suggested_filename == 'Sonar-android.sonarprefs'
        assert download.path().read_bytes() == PRESET.encode('ascii')

        # Real V2 file contents never become V1 actions, even when valid as JSON.
        for fragment in (FULL, FULL[:-1], FULL.ljust(65536), FULL.ljust(65537),
                         PRESET + '~lyricsStyle=blur', PRESET + '~pitchLinked=off',
                         PRESET.ljust(2048, 'a'), PRESET.ljust(2049, 'a')):
            page.evaluate('value => location.hash = value', fragment)
            expect(page.locator('[data-invalid]')).to_be_visible()
            expect(page.locator('dl dd')).to_have_count(0)
            assert open_app.get_attribute('href') is None
            assert save.get_attribute('href') is None and save.get_attribute('download') is None
            page.go_back()
            expect(open_app).to_have_attribute('href', 'sonar://settings/' + PRESET)
            expect(save).to_have_attribute('download', download.suggested_filename)

        # A fresh navigation containing a full profile fragment must not send it either.
        fresh = context.new_page()
        fresh.on('pageerror', lambda error: unexpected.append(str(error)))
        fresh.goto(PAGE + FULL)
        expect(fresh.locator('[data-invalid]')).to_be_visible()
        expect(fresh.locator('[data-file]')).to_be_hidden()
        context.close()
        browser.close()
        assert not unexpected, unexpected


if __name__ == '__main__':
    test_local_download()
    print('PASS: local V1 download, invalid fragments, V2 isolation, back navigation and request checks')
