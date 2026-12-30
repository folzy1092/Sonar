"""WEB-03. Проверка десяти примеров на локальной сборке, без внешних запросов."""
from pathlib import Path
import os
import sys

from playwright.sync_api import expect, sync_playwright

from site_languages import HOST, LANGS, serve

out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
before = '--before' in sys.argv
quick = '--quick' in sys.argv

def check(browser, lang, width):
    errors = []
    page = browser.new_page(viewport={'width':width, 'height':900}, reduced_motion='reduce', has_touch=width < 500)
    page.set_default_timeout(12000)
    page.on('pageerror', lambda e: errors.append(str(e)))
    counter_requests = []
    def respond(route):
        url = route.request.url
        assert '/api/public/users/' not in url, 'Запрос данных слушателя на главной'
        if url == HOST + '/api/status/users':
            counter_requests.append(route.request)
            if width == 320:
                return route.fulfill(status=404, body='Not found')
            return route.fulfill(json={'users': 321})
        return serve(route)
    page.route('**/*', respond)
    page.goto(HOST + ('/' if lang == 'ru' else f'/{lang}/'),wait_until='load')
    page.evaluate('document.fonts.ready')
    assert len(counter_requests) == 1
    assert counter_requests[0].method == 'GET'
    assert '/api/public/users/' not in page.content()
    assert not page.locator('.hero__face,[data-users] [src*="avatar"]').count()
    pill = page.locator('[data-users]')
    if width == 320:
        expect(pill).to_be_hidden()
    else:
        expect(pill).to_contain_text('321')
        expect(pill).to_be_visible()
    root = page.locator('#features')
    if page.locator('[data-cookie-ok]').is_visible():
        page.locator('[data-cookie-ok]').click()
    items = root.locator('.feat')
    assert items.count() == 10
    page.evaluate("""async () => {
      await Promise.all([...document.querySelectorAll('#features img')].map(img=>{
        img.loading='eager'
        return img.decode()
      }))
    }""")
    if lang == 'ru' and width in [375,1280]:
        for i in range(10):
            items.nth(i).scroll_into_view_if_needed()
        for i in range(10):
            items.nth(i).screenshot(path=out/f'card-{i+1}-{width}.png',animations='disabled')
        items.first.screenshot(path=out/f'mix-{width}.png',animations='disabled')
    if before:
        page.close()
        return
    sample = lambda name: root.locator(f'[data-feature="{name}"]')
    assert page.evaluate("innerWidth >= document.documentElement.scrollWidth")
    def measure():
        broken = root.evaluate("""e=>[...e.querySelectorAll('.feat__art,.sample,button,.line,.bar,.mix,.now,.week,.source,.report,.surface,.devices,.demo,.transport,.record,.lyric-player,.style-mini,.credit,.chips,.points,.sheet')].filter(x=>x.clientWidth && (x.scrollWidth>x.clientWidth+1 || x.scrollHeight>x.clientHeight+1)).map(x=>[x.className,x.textContent.slice(0,35),x.clientWidth,x.scrollWidth,x.clientHeight,x.scrollHeight])""")
        assert not broken,(lang,width,broken)
    measure()
    click = lambda b: b.tap() if width<500 else b.press('Enter') if width==1280 else b.click()
    for i,name in enumerate(('mix','lists','lyrics','sound','style','fallback','import','offline','remote','stats')):
        card = sample(name)
        if name in ('lyrics','style','sound','import','offline','stats'):
            continue
        action = card.locator('[data-mode="1"]' if name == 'mix' else '[data-swap]')
        click(action)
        measure()
        if name == 'mix':
            expect(card.locator('[data-queue="1"]')).to_be_visible()
            expect(card.locator('[data-queue="0"]')).to_be_hidden()
            assert card.locator('.mix:visible img').count()==3
        elif name == 'lists':
            assert len(set(card.locator('.line>img[src*="/shots/cv-"]').evaluate_all('els=>els.map(x=>x.src)')))==3
            expect(card.locator('.line:visible')).to_have_count(3)
        elif name == 'remote':
            expect(card.locator('[data-added]:visible')).to_have_count(2)
        else:
            expect(card.locator('[data-added]')).to_be_visible()
        if lang=='ru' and width in [375,1280]:
            items.nth(i).screenshot(path=out/f'changed-{i+1}-{width}.png',animations='disabled')
        click(card.locator('[data-mode="0"]') if name=='mix' else action)
        expect(card.locator('[data-added]:visible')).to_have_count(0)
    style = sample('style')
    expect(style.locator('.style-frame')).to_have_count(2)
    assert style.locator('button').count()==0
    imp = sample('import')
    click(imp.locator('summary'))
    expect(imp.locator('details')).to_have_attribute('open','')
    expect(imp.locator('.missed')).to_be_visible()
    click(imp.locator('summary'))
    expect(imp.locator('.missed')).to_be_hidden()
    shots = page.locator('#shots')
    expect(shots.locator('button,canvas,a,[tabindex],[role=button]')).to_have_count(0)
    expect(shots.locator('img')).to_have_count(2)
    for file in ('desktop','player'):
        img = shots.locator(f'img[src="/shots/{file}.webp"]')
        expect(img).to_be_visible()
        img.evaluate('async el=>{el.loading="eager";await el.decode()}')
        assert img.evaluate('''el => { const r=el.getBoundingClientRect(); return Math.abs(r.width/r.height-el.naturalWidth/el.naturalHeight)<.01 }''')
        assert not img.evaluate('el=>el.matches(":focus") || el.tabIndex >= 0')
        url=page.url
        count=len(page.context.pages)
        img.tap() if width < 500 else img.click()
        assert page.url==url and len(page.context.pages)==count
    player=shots.locator('img[src="/shots/player.webp"]')
    assert player.evaluate('el=>[el.naturalWidth,el.naturalHeight]')==[944,1928]
    assert '27.12.2026' not in shots.inner_text()
    assert sum(map(int,sample('stats').locator('.week span').all_text_contents()))==252
    karaoke = sample('lyrics')
    expect(karaoke.locator('blockquote p')).to_have_count(2)
    assert karaoke.locator('blockquote p').all_text_contents() == ['Они сейчас на нас спят,', 'будильник зазвонит']
    assert not karaoke.evaluate('e=>e.getAnimations({subtree:true}).length')
    assert karaoke.locator('audio').count() == 0
    # Уменьшение движения останавливает часы. Перелистывание доступно вручную.
    expect(karaoke.locator('.lyric-player.running')).to_have_count(0)
    expect(karaoke.locator('blockquote p').nth(1)).to_have_class('active')
    click(karaoke.locator('[data-step="1"]'))
    expect(karaoke.locator('blockquote p').nth(0)).to_have_class('active')
    click(karaoke.locator('[data-step="-1"]'))
    expect(karaoke.locator('blockquote p').nth(1)).to_have_class('active')
    # При обычной скорости меняется и слово, и время. Пауза сохраняет оба.
    if lang == 'ru' and width in (375,1280):
        page.emulate_media(reduced_motion='no-preference')
        click(karaoke.locator('[data-play]'))
        page.wait_for_function('''() => document.querySelector('[data-feature="lyrics"] blockquote p:nth-child(1)').classList.contains("active")''')
        page.wait_for_function('''() => {
          const words=[...document.querySelectorAll('[data-feature="lyrics"] .active span')];
          const values=words.map(w=>parseFloat(w.style.getPropertyValue('--fill')));
          return values[0]===100 && values.slice(1).some(v=>v>0&&v<100) && values.at(-1)===0;
        }''')
        click(karaoke.locator('[data-play]'))
        def position():
            return karaoke.evaluate('''e=>[e.querySelector("output").value,
              ...[...e.querySelectorAll(".active span")].map(s=>s.style.getPropertyValue("--fill"))]''')
        paused = position()
        page.wait_for_timeout(200)
        assert paused == position()
        assert karaoke.evaluate('''e=>[...e.querySelectorAll("blockquote p")].every((line,i,lines)=>
          !i||line.getBoundingClientRect().top>=lines[i-1].getBoundingClientRect().bottom-1)''')
        items.nth(2).screenshot(path=out/f'karaoke-paused-{width}.png')
    assert not errors,errors
    print(lang,width,'10 examples', flush=True)
    page.close()


if __name__ == '__main__':
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--mute-audio'])
        for lang in (['ru'] if before or quick else LANGS):
            for width in ([375,1280] if before or quick else [320,375,390,430,768,1024,1280,1440,1920,2560]):
                check(browser,lang,width)
        browser.close()
