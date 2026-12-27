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
    page.route('**/*', serve)
    page.goto(HOST + ('/' if lang == 'ru' else f'/{lang}/'),wait_until='load')
    page.evaluate('document.fonts.ready')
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
        broken = root.evaluate("""e=>[...e.querySelectorAll('.feat__art,.sample,button,.line,.bar,.mix,.now,.week,.source,.report,.surface,.devices')].filter(x=>x.clientWidth && (x.scrollWidth>x.clientWidth+1 || x.scrollHeight>x.clientHeight+1)).map(x=>[x.className,x.textContent.slice(0,35),x.clientWidth,x.scrollWidth,x.clientHeight,x.scrollHeight])""")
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
    expect(shots.locator('button,canvas')).to_have_count(0)
    expect(shots.locator('img')).to_have_count(2)
    for file in ('desktop','player'):
        img = shots.locator(f'img[src="/shots/{file}.webp"]')
        expect(img).to_be_visible()
        img.evaluate('async el=>{el.loading="eager";await el.decode()}')
    assert sum(map(int,sample('stats').locator('.week span').all_text_contents()))==252
    assert not sample('lyrics').evaluate('e=>e.getAnimations({subtree:true}).length')
    assert not errors,errors
    print(lang,width,'10 examples', flush=True)
    page.close()


if __name__ == '__main__':
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--mute-audio'])
        for lang in (['ru'] if before or quick else LANGS):
            for width in ([375,1280] if before or quick else [375,1280,320,768,1024,1920]):
                check(browser,lang,width)
        browser.close()
