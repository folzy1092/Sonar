"""Публичные страницы собранного сайта. Сеть замкнута на dist."""
from html.parser import HTMLParser
import os
from pathlib import Path
import sys
import time
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1] / 'dist'
HOST = 'https://sonar.test'
LANGS = ('ru','en','uk','es','de','pl')
out = Path(sys.argv[1])
out.mkdir(parents=True,exist_ok=True)
before = '--before' in sys.argv


class Head(HTMLParser):
    def __init__(self):
        super().__init__()
        self.meta = {}
        self.links = {}

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == 'meta':
            self.meta[attrs.get('name',attrs.get('property'))] = attrs.get('content')
        if tag == 'link' and attrs.get('rel') in ('canonical','alternate'):
            self.links[attrs.get('hreflang','canonical')] = attrs.get('href')


def check_head():
    plain = shared = 0
    for path in ROOT.rglob('index.html'):
        head = Head()
        head.feed(path.read_text().partition('</head>')[0])
        image = urlsplit(head.meta.get('og:image',''))
        assert image.hostname == 'try-sonar.ru' and (ROOT/image.path.lstrip('/')).is_file(),path
        if 'noindex' in head.meta.get('robots',''):
            assert not head.links,path
            shared += 1
        else:
            assert set(head.links)=={'canonical','x-default',*LANGS},(path,head.links)
            assert head.links['ru']==head.links['x-default']
            for code, url in head.links.items():
                addr=urlsplit(url)
                assert addr.hostname=='try-sonar.ru' and addr.scheme=='https',url
                dest = ROOT/addr.path.lstrip('/')/'index.html'
                assert dest.is_file() and (code != 'canonical' or dest==path),(path,url)
            plain += 1
    print('canonical',plain,'noindex',shared)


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


def until(page, condition):
    # wait_for_function использует eval, которого на сайте нет в CSP.
    deadline = time.monotonic()+15
    while time.monotonic() < deadline:
        if page.evaluate(condition):
            return
        time.sleep(.05)
    raise AssertionError(condition)


def open_home(page, lang):
    # Без JavaScript DOM уже готов, когда таблицы стилей ещё читаются.
    # Измеряем после загрузки, проверяем обе части и сохраняем исходный предел.
    page.goto(HOST+('/' if lang=='ru' else '/'+lang+'/'), wait_until='load')
    page.evaluate('document.fonts.ready')
    assert page.evaluate("""() => {
      const styles = [...document.querySelectorAll('link[rel="stylesheet"]')]
      return styles.length > 0 && styles.every(link => link.sheet !== null)
    }"""), lang


def shot(page, width, name):
    page.set_viewport_size({'width':width,'height':800})
    art = page.locator('.art-sound')
    art.scroll_into_view_if_needed()
    page.evaluate('document.fonts.ready')
    art.locator('..').screenshot(path=out/(name+'-'+str(width)+'.png'),animations='disabled')


if __name__ == '__main__':
    check_head()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--mute-audio'])
        page = browser.new_page(java_script_enabled=False,viewport={'width':360,'height':800},reduced_motion='reduce')
        page.route('**/*', serve)
        for lang in LANGS:
            open_home(page, lang)
            assert page.locator('html').get_attribute('lang')==lang
            assert page.locator('#features h2').first.is_visible()
            assert page.locator('.art-sound').is_visible()
            assert not page.locator('.art-sound button:visible').count()
            width, viewport = page.evaluate('[document.documentElement.scrollWidth, innerWidth]')
            assert width <= viewport,(lang,width,viewport)
            if before and lang=='ru':
                for width in (360,1280):
                    shot(page,width,'before')
                page.set_viewport_size({'width':360,'height':800})
        page.close()
        print('6 языков без JavaScript')
        if not before:
            errors=[]
            page = browser.new_page(viewport={'width':360,'height':800},reduced_motion='reduce')
            page.route('**/*', serve)
            page.on('pageerror', lambda err: errors.append(str(err)))
            page.add_init_script("""window.started=0; window.openContexts=[];
              window.gains = []
              const Audio = window.AudioContext
              window.AudioContext = class extends Audio {
                constructor(...args){super(...args);openContexts.push(this)}
                createGain(){
                  const gain=super.createGain()
                  gains.push(gain.gain)
                  return gain
                }
                createBufferSource(){
                  const n=super.createBufferSource(), begin=n.start.bind(n)
                  n.start=(...args)=>{window.started++;window.channels=n.buffer.numberOfChannels;window.frames=n.buffer.length;window.rate=this.sampleRate;begin(...args)}
                  return n
                }
              }""")
            for lang in LANGS:
                open_home(page, lang)
                root=page.locator('[data-transition-demo]')
                play=root.locator('.listen')
                play.wait_for()
                assert page.evaluate('started===0 && !openContexts.length')
                if lang=='ru':
                    for size in (360,1280):
                        shot(page,size,'proposal')
                for width in (320,360,768,1280):
                    page.set_viewport_size({'width':width,'height':800})
                    assert root.evaluate('(e)=>e.scrollWidth<=e.clientWidth && e.parentNode.scrollHeight<=e.parentNode.clientHeight+1'),(lang,width)
                smooth=root.locator('[data-curve="smooth"]')
                linear=root.locator('[data-curve="linear"]')
                graph=root.locator('path[stroke]').first
                assert smooth.get_attribute('aria-pressed') == 'true'
                assert '71' in root.locator('.level').inner_text()
                first=graph.get_attribute('d')
                linear.press('Enter')
                assert linear.get_attribute('aria-pressed') == 'true' and graph.get_attribute('d') != first
                assert '50' in root.locator('.level').inner_text()
                assert page.evaluate('started===0 && !openContexts.length')
                if lang=='ru':
                    shot(page,360,'linear')
                    page.set_viewport_size({'width':1280,'height':800})
                one=root.locator('[data-width="1"]')
                long_path=root.locator('path[stroke]').first.get_attribute('d')
                one.press('Enter')
                assert one.get_attribute('aria-pressed')=='true'
                assert long_path != root.locator('path[stroke]').first.get_attribute('d')
                assert page.evaluate('started===0')
                play.press('Space')
                until(page, 'started===1')
                assert page.evaluate('channels===2 && frames===5*rate && gains.length===2')
                assert page.evaluate('gains[0].value===0 && gains[1].value===1')
                smooth.press('Space')
                until(page, 'gains[0].value>.99 && gains[1].value<.01')
                assert page.evaluate("started===1 && openContexts.length===1 && openContexts[0].state==='running'")
                assert '71' in root.locator('.level').inner_text()
                assert root.locator('line').get_attribute('opacity')=='0'
                root.locator('[data-width="4"]').click()
                until(page, "openContexts.every(c=>c.state==='closed')")
                assert page.evaluate('started===1')
            play.click()
            until(page, 'started===2')
            until(page, "openContexts.every(c=>c.state==='closed')")
            assert root.locator('output').inner_text()=='0:00 / 0:05'
            page.emulate_media(reduced_motion='no-preference')
            play.click()
            until(page, 'started===3')
            until(page, "document.querySelector('.graph line').getAttribute('opacity')==='.82'")
            page.emulate_media(reduced_motion='reduce')
            until(page, "document.querySelector('.graph line').getAttribute('opacity')==='0'")
            play.press('Space')
            until(page, "openContexts.every(c=>c.state==='closed')")
            page.evaluate("() => {window.AudioContext=class { constructor(){ throw Error('unavailable') }}}")
            play.click()
            assert root.locator('[role=status]').is_visible()
            assert not errors,errors
            print('6 языков, клавиатура, 5 секунд, две кривые без перезапуска, смена длины, отказ и reduced motion')
        browser.close()
