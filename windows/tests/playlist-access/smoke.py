"""Проверяет локальный макет Q8. Передай путь к сгенерированному playlist.html."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

source = Path(sys.argv[1]).resolve()
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(viewport={'width': 1240, 'height': 940}, locale='ru-RU')
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.on('request', lambda r: errors.append(r.url) if r.url.startswith('http') else None)
    page.goto(source.as_uri())
    page.set_default_timeout(3000)
    page.evaluate('document.fonts.ready')
    def click(name):
        page.locator('#'+name).click()

    def capture(name):
        if os.getenv('SONAR_PREVIEW_SHOTS'):
            page.locator('#frame').screenshot(path=source.parent / (name+'.png'))

    def layout():
        result = page.evaluate("""() => {
          const rows = [...document.querySelectorAll('.row')]
          const box = document.querySelector('#frame')
          return [box.scrollWidth - box.clientWidth,
            new Set(rows.map(x=>x.offsetHeight)).size,
            rows.every(x=>x.scrollWidth <= x.clientWidth+1),
            rows.every(x=>x.querySelector('.meta').clientWidth > 65)]
        }""")
        assert result == [0, 1, True, True], result

    pink = page.locator('[data-item="501"]')
    expect(pink).to_have_class('row locked')
    capture('playlist-dark')
    click('side')
    expect(page.locator('aside .q')).to_have_count(3)
    expect(page.locator('aside')).not_to_contain_text('Pink + White')
    click('queue')
    expect(page.locator('.row')).to_have_count(3)
    expect(pink).to_have_count(0)
    click('liked')
    expect(pink).to_have_count(1)
    expect(page.locator('.locked')).to_have_count(0)
    click('list')
    click('side')
    click('sort')
    expect(page.locator('.cut')).to_have_count(0)
    expect(pink).to_have_class('row locked')
    click('sort')
    page.locator('#song-501').focus()
    page.keyboard.press('Enter')
    expect(page.locator('#find-501')).to_be_focused()
    page.keyboard.press('Escape')
    expect(page.locator('#song-501')).to_be_focused()
    click('why-501')
    click('find-501')
    expect(page.locator('h1')).to_have_text('Поиск')
    expect(page.locator('.locked')).to_have_count(0)
    click('list')
    for platform in ['Windows', 'iPhone', 'Android']:
        click(platform)
        for theme in ['dark', 'light']:
            for fade in ['strong','soft']:
                click(fade)
                for size in [100, 150]:
                    layout()
                    click('scale')
                if platform=='Windows':
                    click('side')
                    layout()
                    click('scale')
                    layout()
                    click('scale')
                    click('side')
            click('theme')
        click('strong')
        capture(platform+'-before')
        click('remove-499')
        expect(pink.locator('.num')).to_have_text('500')
        expect(pink.locator('.reason')).to_have_count(0)
        expect(page.locator('#song-500')).to_be_focused()
        expect(page.locator('#result')).to_contain_text('Pink + White')
        capture(platform+'-after')
        click('undo')
        expect(pink).to_have_class('row locked')
        expect(page.locator('#song-499')).to_be_focused()
    click('iPhone')
    click('theme')
    click('soft')
    capture('playlist-light-soft')
    click('remove-499')
    capture('playlist-phone')
    click('undo')
    for width in [360, 390, 412, 768, 1280]:
        page.set_viewport_size({'width':width,'height':900})
        click('Windows')
        layout()
        click('scale')
        layout()
        click('scale')
    page.emulate_media(forced_colors='active', reduced_motion='reduce')
    layout()
    expect(pink.locator('.reason')).to_be_visible()
    assert not errors, errors
    browser.close()
    print('Q8 — 43 проверки раскладки и сценарии очереди, сортировки, удаления, поиска и Любимых прошли.')
