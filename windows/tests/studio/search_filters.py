"""K07/K08. Синтетические метаданные, без сети, живые фильтры и управление выдачей."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce', has_touch=True)
    page.set_default_timeout(10000)
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    button = lambda name:page.get_by_role('button',name=name,exact=True).first
    rows = page.locator('[data-search-key^="track:"]')
    def expect_count(n):
        page.wait_for_function("""n => document.querySelectorAll('[data-search-key^="track:"]').length === n""",arg=n)
    try:
        page.goto(base+'/tests/studio/search.html?filters',wait_until='commit')
        field = page.locator('header input').first
        field.wait_for(timeout=45000)
        field.fill('Север')
        button('Треки').click()
        expect_count(40)
        button('Фильтры поиска').press('Enter')
        inputs = page.locator('form.filters input')
        inputs.nth(0).fill('2024')
        expect_count(20)
        button('Доступно офлайн').click()
        expect_count(4)
        inputs.nth(1).fill('122')
        expect_count(3)
        inputs.nth(3).fill('120')
        expect_count(1)
        assert rows.first.get_attribute('data-search-key')=='track:sc:3'
        button('Сохранить поиск').click()
        button('Сохранено').wait_for()
        page.screenshot(path=out/'filters.png')
        button('Сбросить фильтры').click()
        expect_count(40)
        page.locator('.bookmark button').first.click()
        expect_count(1)
        rows.first.press('Shift+Enter')
        assert page.evaluate('audit.queue')==['sc:3']
        rows.first.focus()
        page.evaluate('audit.away()')
        button('Назад').click()
        expect_count(1)
        assert page.evaluate("filtersFixture.search.filters.year") == 2024
        button('Фильтры поиска').click()
        page.locator('.bookmark').first.wait_for()
        page.evaluate("filtersFixture.account.user={id:'b',username:'test'}")
        page.locator('.bookmark').first.wait_for(state='detached')
        page.evaluate("filtersFixture.account.user={id:'a',username:'test'}")
        page.locator('.bookmark').first.wait_for()
        page.locator('.bookmark button').last.click()
        page.locator('.bookmark').first.wait_for(state='detached')
        assert not page.evaluate('audit.play')
        assert not errors, errors
        print('40 → 20 → 4 → 3 → 1, saved, queue, return, account isolation and removal OK')
    finally:
        print(errors[:2],rows.count())
        page.screenshot(path=out/'last.png')
        browser.close()
