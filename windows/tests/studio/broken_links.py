"""N08. Подбор источника по отметкам HTTP 404 с проверкой перед изменением."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect
from batch_fixture import populate

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    page.add_init_script("""localStorage.setItem('sonar.removed_tracks',JSON.stringify(['sc:1','sc:2','sc:3','sc:100','ym:20']))""")
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    button=lambda name:page.get_by_role('button',name=name,exact=True)
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        populate(page)
        page.locator('#tracks .row.list').first.wait_for()
        page.screenshot(path=out/'alert.png',animations='disabled')
        button('Недоступные ссылки: 3').click()
        modal=page.locator('dialog.playlist-dialog[open]')
        select=lambda text:modal.get_by_text(text,exact=True).first.click()
        modal.wait_for()
        assert run('log')==[]
        select('Подобрать другой источник')
        expect(modal.get_by_text('Нет подходящей записи',exact=True)).to_be_visible()
        assert run('log')==[]
        page.screenshot(path=out/'alternatives.png',animations='disabled')
        run("pinned['sc:2']='sc'")
        select('Применить')
        expect(modal.get_by_text('Готово: 1 · Ошибок: 2')).to_be_visible()
        assert run('log')==[['pin','sc:1','ym']],run('log')
        select('Повторить ошибки')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 1')).to_be_visible()
        assert run('log')==[['pin','sc:1','ym'],['pin','sc:2','ym']]
        page.keyboard.press('Escape')
        expect(button('Недоступные ссылки: 3')).to_be_visible()
        assert not errors,errors
        print('N08 · 404, кандидат, устаревший выбор, повтор, отсутствие замены, исходная метка до прослушивания')
    finally:
        print(errors)
        if page.locator("dialog[open]").count():print(page.locator("dialog[open]").first.inner_text()[:440])
        browser.close()
