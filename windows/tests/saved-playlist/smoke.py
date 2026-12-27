"""WIN-U5-01: two real entry buttons, synthetic IPC and no provider traffic."""
import os
from playwright.sync_api import sync_playwright,expect
base=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5344')
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(locale='ru',viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith(base+'/') else r.abort())
    errors=[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.goto(base+'/tests/saved-playlist/fixture.html',wait_until='domcontentloaded')
    page.wait_for_function('!!window.fixture',timeout=90000)
    run=page.evaluate
    a,second,b=[page.locator('#'+k+' button') for k in ('a','a2','b')]
    dialog=page.get_by_role('alertdialog')
    def assert_state(button,value):
        expect(button).to_have_attribute('aria-pressed',str(value).lower())
        expect(button).to_be_enabled()
    def agree():
        dialog.get_by_role('button',name='Удалить',exact=True).click()
        expect(dialog).to_have_count(0)
    def ids_match():
        assert run('JSON.stringify(fixture.db().map(p=>p.id).sort())===JSON.stringify(fixture.ui().sort())')
    for n in range(3):
        before=run('fixture.calls.length')
        run("fixture.pause('import_create');document.querySelector('#a button').click();document.querySelector('#a2 button').click()")
        page.wait_for_function('fixture.waiting()')
        assert run('fixture.calls.length')==before+1
        expect(second).to_be_disabled()
        if n==0:
            b.click();assert_state(b,True) # Independent source: same title, different identity.
        run('fixture.release()');assert_state(a,True);assert_state(second,True);ids_match()
        expect(page.locator('#toast')).to_contain_text('Не удалось обновить остальные плейлисты.')
        run('fixture.reopen()');assert_state(a,True)
        a.click();page.keyboard.press('Escape');expect(dialog).to_have_count(0);assert_state(a,True);expect(a).to_be_focused()
        second.click();page.mouse.click(4,4);expect(dialog).to_have_count(0);assert_state(second,True);expect(second).to_be_focused()
        second.click();agree();assert_state(a,False);assert_state(second,False);assert_state(b,True);ids_match()
        expect(page.locator('#toast')).to_contain_text('удалён. Не удалось обновить остальные плейлисты.')
    run("fixture.fail(true)");a.click();assert_state(a,False);ids_match()
    expect(page.locator('#toast')).to_contain_text('fixture refused')
    run("fixture.fail(false);fixture.pause('import_create')");a.click();page.wait_for_function('fixture.waiting()')
    run('fixture.switchOwner();fixture.release()');assert_state(a,False);assert_state(b,True);ids_match()
    a.click();assert_state(a,True)
    run("fixture.pause('remove_saved_playlist')");a.click();agree();page.wait_for_function('fixture.waiting()')
    run('fixture.switchOwner();fixture.release()');assert_state(a,False);assert_state(b,True);ids_match()
    assert run('fixture.calls.filter(x=>x.cmd==="remove_saved_playlist").every(x=>x.scopeToken&&x.revision&&x.source==="scpl:1")')
    assert not errors,errors
    print('PASS 3× add/remove with reread failure, remount, cancel/Esc/backdrop, two open buttons, independent source and same title, rejected write and owner switch during add and delete.')
