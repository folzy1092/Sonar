"""Real MixPage in Chromium with local-only synthetic IPC, no real music or accounts."""
import os
from playwright.sync_api import sync_playwright, expect
url=os.getenv('SONAR_FIXTURE','http://127.0.0.1:5284').rstrip('/')+'/tests/recommendation-save/fixture.html'
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--no-proxy-server','--no-sandbox'])
    page=browser.new_page(viewport={'width':1280,'height':720},locale='ru',reduced_motion='reduce')
    errors=[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.route('https://**',lambda route:route.abort())
    page.goto(url,wait_until='domcontentloaded')
    page.wait_for_function('!!window.fixture',timeout=20000)
    add=page.get_by_role('button',name='В мои плейлисты',exact=True)
    remove=page.get_by_role('button',name='Убрать из моих плейлистов',exact=True)
    expect(add).to_be_enabled()
    page.evaluate('fixture.pause(true)')
    add.evaluate('(el)=>{el.click();el.click();el.click()}')
    page.wait_for_function('fixture.paused()')
    expect(add).to_be_disabled()
    assert page.evaluate('fixture.calls.length')==1
    page.evaluate('fixture.resolve();fixture.pause(false)')
    expect(remove).to_be_enabled()
    assert page.evaluate('fixture.count()')==2
    old=page.evaluate('fixture.saved().id')
    page.evaluate('fixture.reopen()')
    expect(remove).to_be_enabled()
    remove.click()
    expect(page.get_by_text('Новое для тебя (копия)',exact=True)).to_be_visible()
    page.get_by_role('button',name='Удалить',exact=True).click()
    expect(add).to_be_enabled()
    assert page.evaluate('fixture.count()')==1
    assert page.evaluate('fixture.calls.at(-1).id')==old
    assert page.evaluate('fixture.ids()')==['pl_unrelated_0']
    # New snapshot gets a distinct copy; previous recommendation remains intact.
    add.click();expect(remove).to_be_enabled()
    first=page.evaluate('fixture.saved().id')
    page.evaluate('fixture.setSnapshot(1)');expect(add).to_be_enabled()
    add.click();expect(remove).to_be_enabled()
    assert page.evaluate('fixture.saved().id')!=first
    assert page.evaluate('fixture.count()')==3
    # A pending confirmation cannot delete when account scope changes.
    remove.click();page.evaluate('fixture.switchScope()')
    page.get_by_role('button',name='Удалить',exact=True).click()
    expect(add).to_be_enabled()
    assert page.evaluate('fixture.count()')==1
    assert page.evaluate('fixture.calls.filter(x=>x.cmd==="remove_recommendation").length')==1
    # Interrupted add from old account cannot write into the new account or paint a saved state.
    page.evaluate('fixture.pause(true)');add.click();page.wait_for_function('fixture.paused()')
    page.evaluate('fixture.switchScope();fixture.resolve();fixture.pause(false)')
    expect(add).to_be_enabled()
    assert page.evaluate('fixture.count()')==1
    # Both reads may fail after commit; the receipt, counter and checked button survive.
    page.evaluate('fixture.refuse(true)')
    add.click();expect(remove).to_be_enabled()
    assert page.evaluate('fixture.ui().includes(fixture.saved().id)')
    expect(page.locator('#toast')).to_contain_text('Не удалось обновить остальные плейлисты.')
    page.evaluate('fixture.reopen()')
    retry=page.get_by_role('button',name='Повторить',exact=True)
    expect(retry).to_be_enabled()
    assert add.count()==0
    page.evaluate('fixture.refuse(false)');retry.click();expect(remove).to_be_enabled()
    page.evaluate('fixture.refuse(true)')
    remove.click();page.get_by_role('button',name='Удалить',exact=True).click();expect(add).to_be_enabled()
    assert page.evaluate('fixture.ui().length===1 && fixture.count()===1')
    assert not errors,errors
    print('PASS: add, 3 rapid clicks, reopen, exact confirm/remove, new snapshot, stale confirmation and stale add; unrelated preserved')
    browser.close()
