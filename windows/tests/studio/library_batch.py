"""N04. Предпросмотр и повтор только ошибочных правок, без реальной библиотеки."""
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
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    button=lambda name:page.get_by_role('button',name=name,exact=True)
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        populate(page)
        button('Выбрать треки').click()
        button('Выбрать все').click()
        page.screenshot(path=out/'selection.png',animations='disabled')
        edit=button('Изменить выбранные треки')
        page.set_viewport_size({'width':470,'height':650})
        page.screenshot(path=out/'narrow-selection.png',animations='disabled')
        assert edit.evaluate('el=>el.getBoundingClientRect().right<=innerWidth')
        page.set_viewport_size({'width':1280,'height':720})
        edit.click()
        modal=page.locator('dialog.playlist-dialog[open]')
        select=lambda text:modal.get_by_text(text,exact=True).first.click()
        close=lambda:modal.get_by_role('button',name='Закрыть',exact=True).click()
        modal.wait_for()
        page.screenshot(path=out/'choose.png',animations='disabled')
        for width,height,lang,sz in [(1340,1240,'uk',16),(1240,720,'pl',16),(1920,1080,'es',16),(470,650,'de',24),(1280,720,'en',16),(1280,720,'ru',16)]:
            page.set_viewport_size({'width':width,'height':height})
            run("""([lang,sz]) => {
              fixture.settings.set('general.language',lang)
              fixture.settings.set('appearance.surface',lang==='de'?'monolith':'classic')
              fixture.settings.set('appearance.font_size',sz)
            }""",[lang,sz])
            page.wait_for_timeout(180)
            if lang!='ru': assert 'Изменить выбранные' not in modal.inner_text(),lang
            page.screenshot(path=out/f'choose-{lang}.png',animations='disabled')
            assert modal.evaluate('(el)=>[el,...el.querySelectorAll(".body,button,.seg")].every(x=>x.scrollWidth<=x.clientWidth+2)'),lang
        select('Ночь')
        select('Проверить список')
        expect(modal.get_by_text('К изменению: 2',exact=True)).to_be_visible()
        assert run('log')==[]
        page.screenshot(path=out/'preview.png',animations='disabled')
        select('Применить')
        select('Повторить ошибки')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 0')).to_be_visible()
        assert run('log')==[['tag','sc:1','run','night'],['tag','sc:2','night'],['tag','sc:2','night']],run('log')
        close()
        edit.click()
        select('Играть из')
        select('Яндекс Музыка')
        select('Проверить список')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 1')).to_be_visible()
        assert run('pinned')=={'sc:1':'ym','sc:2':'ym'}
        close()
        edit.click()
        select('Скачать')
        select('Проверить список')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 0')).to_be_visible()
        assert run('saved.size')==3
        close()
        edit.click()
        select('Удалить из скачанного')
        select('Проверить список')
        select('Применить')
        assert run('saved.size')==3
        select('Удалить')
        expect(modal.get_by_text('Готово: 3 · Ошибок: 0')).to_be_visible()
        assert run('saved.size')==0
        close()
        edit.click()
        select('Проверить список')
        run('layers.account.sessionGeneration++')
        modal.wait_for(state='hidden')
        assert not errors,errors
        print('N04 · предпросмотр, повторы, частичная ошибка, повтор ошибки, источник, скачивание, удаление, смена сессии')
    finally:
        print(errors)
        if page.locator("dialog[open]").count():print(page.locator("dialog[open]").first.inner_text()[:440])
        browser.close()
