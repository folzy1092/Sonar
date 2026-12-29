"""From windows/ run Vite on port 5284 and set SONAR_CHROMIUM to a Chromium executable."""
import os
from playwright.sync_api import sync_playwright,expect
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page=browser.new_page(locale='ru', viewport={'width':1280,'height':768})
    page.set_default_timeout(5000)
    errors=[]
    page.on('pageerror',lambda e: (errors.append(str(e)),print(e)))
    origin=os.getenv('SONAR_FIXTURE','http://127.0.0.1:5284')
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith(origin+'/') else r.abort())
    page.goto(origin+'/tests/windows-ui/fixture.html')
    page.wait_for_function('!!window.fixture',timeout=20000)
    def btn(name):return page.get_by_role('button',name=name,exact=True)
    add=btn('В мои плейлисты')
    remove=btn('Убрать из моих плейлистов')
    add.evaluate('b=>{b.click(); b.click()}')
    expect(remove).to_be_enabled()
    assert page.evaluate('fixture.lists.length')==1
    page.evaluate('fixture.reopen()')
    remove.click()
    btn('Отмена').click()
    expect(page.get_by_role('alertdialog')).to_have_count(0)
    expect(remove).to_be_enabled()
    remove.click()
    btn('Удалить').click()
    expect(add).to_be_enabled()
    assert page.evaluate('fixture.lists.length')==0
    btn('Разделы Главной').click()
    expect(page.locator('dialog[open]')).to_be_visible()
    page.mouse.click(6,6)
    expect(page.locator('dialog[open]')).to_have_count(0)
    btn('Подбор музыки').click()
    panel=page.locator('[data-local-menu=wave]')
    expect(panel).to_contain_text('Какое настроение?')
    expect(panel).to_contain_text('Сколько нового?')
    page.mouse.click(6,6)
    expect(panel).to_have_count(0)
    for width in (740,1280,3000):
        page.set_viewport_size({'width':width,'height':768})
        btn('Друзья').click()
        friends=page.get_by_role('dialog',name='Друзья')
        expect(friends.locator('.row')).to_have_count(30)
        rect=friends.bounding_box()
        assert rect['width']<width*.8 and rect['height']<480
        assert (rect['width']>600)==(width==3000)
        page.keyboard.press('Escape')
        expect(friends).to_have_count(0)
        field=page.locator('#bar input')
        field.click()
        expect(page.get_by_role('option',name='Bro ++')).to_be_visible()
        page.mouse.click(6,6)
        expect(page.locator('#title-results')).to_have_count(0)
    field.click()
    field.fill('Тре')
    expect(page.get_by_role('option',name='Трек 1')).to_be_visible()
    field.fill('')
    field.press('ArrowDown')
    field.press('Enter')
    assert page.evaluate('fixture.search.query')=='Bro ++'
    page.set_viewport_size({'width':1280,'height':768})
    page.evaluate('fixture.queue()')
    scroll=page.locator('[data-queue-scroll]')
    rows=scroll.locator('[data-queue-entry]')
    # «Сейчас играет» и «Далее» используют один компонент. Окно растёт только у «Далее».
    def check_queue(upcoming):
        expect(rows).to_have_count(1+upcoming)
        expect(scroll.locator('[aria-current=true]')).to_have_count(1)
        expect(rows.first.locator('[aria-current=true]')).to_contain_text('Ряд 0')
        ids=rows.evaluate_all('rows => rows.map(row => Number(row.dataset.queueEntry))')
        assert ids==list(range(1,upcoming+2)),ids
    check_queue(36)
    for count in (56,76,96):
        scroll.evaluate('el=>el.scrollTop=el.scrollHeight')
        check_queue(count)
    expect(scroll.locator('.queue-label')).to_have_count(0)
    assert rows.last.get_attribute('data-queue-entry')=='97'
    assert not errors,errors
    browser.close()
    print('PASS: save, reopen, cancel, remove, home dialogs, friends and search at 740/1280/3000, 500-track queue')
