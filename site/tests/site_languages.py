"""Проверка всех языков в собранном Astro, без запросов к опубликованному сайту."""
from html.parser import HTMLParser
import base64
import json
import os
from pathlib import Path
import struct
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

ROOT = Path(os.getenv('SONAR_SITE_DIST', Path(__file__).resolve().parents[1] / 'dist')).resolve()
HOST = 'https://sonar.test'
PUBLIC = 'https://try-sonar.ru'
LOCALES = dict(ru='ru_RU', en='en_US', uk='uk_UA', es='es_ES', de='de_DE', pl='pl_PL')
LANGS = tuple(LOCALES)
PRIVATE = {'404', 'account', 'settings-share', 'p', 't'}


class Head(HTMLParser):
    def __init__(self):
        super().__init__()
        self.meta = {}
        self.links = {}
        self.lang = self.title = ''
        self.in_title = False

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == 'html':
            self.lang = attrs['lang']
        if tag == 'title':
            self.in_title = True
        if tag == 'meta':
            key = attrs.get('name', attrs.get('property'))
            if key and (key.startswith('og:') or key in ('description', 'robots')):
                assert key not in self.meta, key
            self.meta[key] = attrs.get('content')
        if tag == 'link' and attrs.get('rel') in ('canonical', 'alternate'):
            code = attrs.get('hreflang', 'canonical')
            assert code not in self.links, code
            self.links[code] = attrs['href']

    def handle_data(self, data):
        if self.in_title:
            self.title += data

    def handle_endtag(self, tag):
        if tag == 'title':
            self.in_title = False


def page_paths():
    for path in sorted([*ROOT.rglob('index.html'), ROOT / '404.html']):
        parts = list(path.relative_to(ROOT).parts[:-1])
        lang = parts.pop(0) if parts and parts[0] in LANGS else 'ru'
        slug = '404' if path.name == '404.html' else '/'.join(parts)
        yield path, lang, slug


def check_head():
    pages = {}
    for path, lang, slug in page_paths():
        head = Head()
        head.feed(path.read_text().partition('</head>')[0])
        assert head.lang == lang and head.meta['og:locale'] == LOCALES[lang], path
        assert head.title.strip() and head.meta['og:title'] == head.title, path
        assert head.meta['description'] and head.meta['og:description'] == head.meta['description'], path
        assert head.meta['twitter:card'] == 'summary_large_image', path
        name = {'': 'home', 't': 'track', 'p': 'playlist', '404': 'home'}.get(slug, slug)
        image = f'/og/{lang}/{name}.png'
        assert head.meta['og:image'] == PUBLIC + image, path
        with (ROOT / image[1:]).open('rb') as f:
            header = f.read(24)
        assert header[:8] == b'\x89PNG\r\n\x1a\n', path
        assert struct.unpack('>II', header[16:]) == (1200, 630), path
        assert (head.meta['og:image:width'], head.meta['og:image:height']) == ('1200', '630'), path
        assert ('noindex' in head.meta.get('robots', '')) == (slug in PRIVATE), path
        if slug in PRIVATE:
            assert not head.links, path
        else:
            # У каждого перевода должны совпасть весь набор альтернатив и ссылка на саму страницу.
            expected = {code: PUBLIC + ('/' if code == 'ru' else f'/{code}/') + slug for code in LANGS}
            assert head.links == {**expected, 'x-default': expected['ru'], 'canonical': expected[lang]}, path
            assert head.meta['og:url'] == expected[lang], path
        pages.setdefault(slug, set()).add(lang)
    assert PRIVATE < pages.keys() and all(codes == set(LANGS) for codes in pages.values()), pages
    print('canonical', (len(pages) - len(PRIVATE)) * len(LANGS), 'noindex', len(PRIVATE) * len(LANGS))


def serve(route):
    address = urlsplit(route.request.url)
    if address.hostname != 'sonar.test':
        return route.abort()
    path = (ROOT/address.path.lstrip('/')).resolve()
    if path.is_dir():
        path = path/'index.html'
    if not path.is_relative_to(ROOT) or not path.is_file():
        return route.abort()
    return route.fulfill(path=path)


def no_script(browser):
    count = 0
    for path, lang, slug in page_paths():
        page = browser.new_page(java_script_enabled=False, viewport={'width': 320, 'height': 800})
        page.route('**/*', serve)
        page.goto(HOST + '/' + str(path.relative_to(ROOT)), wait_until='load')
        page.evaluate('document.fonts.ready')
        assert page.locator('html').get_attribute('lang') == lang
        assert page.locator('main').inner_text().strip(), path
        assert page.evaluate("Array.from(document.styleSheets).some(s => s.cssRules.length)"), path
        assert page.evaluate('document.documentElement.scrollWidth <= innerWidth'), path
        assert page.locator('main :is(button,input,select):enabled:visible').count() == 0, path
        if slug in ('t', 'p', 'status', 'pay', 'account', 'settings-share'):
            assert 'JavaScript' in page.locator('main').inner_text(), path
        if not slug:
            assert page.locator('.hero__field svg').is_visible()
            assert page.locator('.hero__cta a:visible').first.get_attribute('href').endswith('/download')
        if slug in ('', 'download'):
            assert page.locator('[data-dl-btn]:visible').count() == 3, path
        if slug == 'faq':
            assert page.locator('[data-qa-body]:visible').count() == page.locator('[data-qa]').count(), path
        page.close()
        count += 1
        if count % 16 == 0:
            print('Checked', count, flush=True)
    print('No JS', count, 'pages at 320px')


def long_names(browser):
    title = 'Abcdefghi' * 16
    track = {'v': 1, 't': title, 'a': title, 'src': 'sc', 'ids': {'sc': '123'}, 'play': 'sc'}
    data = base64.urlsafe_b64encode(json.dumps(track).encode()).decode().rstrip('=')
    for lang in LANGS:
        page = browser.new_page(viewport={'width': 320, 'height': 720}, reduced_motion='reduce',
                                user_agent='Mozilla/5.0 (Linux; Android 15)')
        page.route('**/*', serve)
        base = HOST if lang == 'ru' else HOST + '/' + lang
        page.goto(base + '/t/#' + data)
        page.locator('[data-listen]').wait_for()
        assert page.locator('[data-title]').inner_text() == title, lang
        page.evaluate('document.fonts.ready')
        for width in [320, 1280]:
            page.set_viewport_size({'width': width, 'height': 720})
            assert page.evaluate("""() => {
              const title = document.querySelector('[data-title]').getBoundingClientRect()
              const actions = document.querySelector('[data-actions]')
              const buttons = [...actions.querySelectorAll('.btn')].map(b => b.getBoundingClientRect())
              return document.documentElement.scrollWidth <= innerWidth &&
                buttons.every((b,i) => b.width>=44 && b.height>=44 && b.x>=0 && b.right<=innerWidth &&
                  (innerWidth<=560 ? b.bottom<=innerHeight : b.top>=title.bottom) &&
                  buttons.slice(i+1).every(c=>b.right<=c.x || c.right<=b.x || b.bottom<=c.y || c.bottom<=b.y))
            }"""), (lang, width)
        page.set_viewport_size({'width': 320, 'height': 720})
        page.goto(base + '/download#android')
        page.locator('[data-panel="android"]').wait_for()
        for name in ['windows', 'ios', 'android']:
            page.locator(f'[data-tab="{name}"]').press('Enter')
            page.locator(f'[data-panel="{name}"] [data-dl-btn]').wait_for()
            assert page.locator('[data-panel]:visible').count() == 1
            assert page.evaluate('document.documentElement.scrollWidth <= innerWidth'), (lang, name)
        page.close()
    print('Long titles and download tabs', len(LANGS), 'languages')


if __name__ == '__main__':
    check_head()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
        no_script(browser)
        long_names(browser)
        browser.close()
