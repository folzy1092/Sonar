"""N01. Реальный экран медиатеки с локальным адаптером чтения и обмена."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce', locale='ru-RU')
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e:errors.append(str(e)))
    run = page.evaluate
    dialog = page.get_by_role('dialog')
    button = lambda name: dialog.get_by_role('button',name=name,exact=True)
    row = lambda name: dialog.locator('.line').filter(has=page.get_by_role('button',name=name,exact=True))
    def add(name):
        button('Новая папка').click()
        dialog.get_by_role('textbox').fill(name)
        dialog.get_by_role('textbox').press('Enter')
        button(name).wait_for()
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        run("""async () => {
          studio.setup()
          layers.account.checked = true
          fixture.settings.verifiedProfileStamp = () => 'device'
          window.folders = {}
          fixture.api.collectionFolders = async (token, old, edits) => {
            if (token !== 'device') throw Error('context')
            const ok = !edits || JSON.stringify(old)===JSON.stringify(folders)
            if (ok && edits) Object.assign(folders,edits)
            return [ok,structuredClone(folders)]
          }
          fixture.api.playlists = async () => [{name:'Весна',id:'pl_1',track_count:1,covers:[],hidden:false}]
          await fixture.library.load(true)
          studio.router.go('library')
        }""")
        page.set_default_timeout(12000)
        page.get_by_role('tab',name='Плейлисты',exact=True).click()
        show = page.locator('.block .playlist-btn').filter(has_text='Папки')
        show.click()
        button('Весна').wait_for()
        add('Дорога')
        button('Дорога').click()
        add('Ночью')
        button('Назад').click()
        row('Весна').get_by_text('Переместить в папку').click()
        button('Дорога').click()
        button('Ночью').click()
        button('Переместить сюда').click()
        button('Весна').wait_for()
        page.screenshot(path=out/'nested.png')
        button('Отменить').click()
        expect(button('Весна')).to_have_count(0)
        button('Назад').click()
        button('Назад').click()
        button('Весна').wait_for()
        row('Дорога').get_by_label('Переименовать').click()
        dialog.get_by_role('textbox').fill('В путь')
        button('Переименовать').click()
        button('В путь').wait_for()
        row('В путь').get_by_label('Удалить').click()
        button('Удалить').click()
        button('Ночью').wait_for()
        button('Отменить').click()
        button('В путь').wait_for()
        row('В путь').get_by_text('Переместить в папку').click()
        expect(button('В путь')).to_be_disabled()
        button('Отмена').click()
        run("folders[Object.keys(folders).find(key=>folders[key]==='В путь')]='С телефона'")
        row('В путь').get_by_label('Переименовать').click()
        dialog.get_by_role('textbox').fill('Из окна')
        button('Переименовать').click()
        dialog.get_by_role('alert').wait_for()
        button('С телефона').click()
        button('Ночью').wait_for()
        page.set_viewport_size({'width':480,'height':590})
        page.screenshot(path=out/'conflict.png')
        assert run('document.querySelector("dialog").scrollWidth <= document.querySelector("dialog").clientWidth')
        page.keyboard.press('Escape')
        expect(dialog).to_have_count(0)
        show.click()
        button('С телефона').click()
        button('Ночью').wait_for()
        assert not errors, errors[:2]
        print('N01 OK')
    except Exception:
        print(errors[:2],run('document.body.innerText.slice(-320)'))
        page.screenshot(path=out/'issue.png')
        raise
    finally:
        browser.close()
