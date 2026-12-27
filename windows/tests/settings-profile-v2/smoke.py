"""Exercise the Windows file entry, real Svelte dialog, theme and Player; only native IPC is mocked."""
import json, os, re
from pathlib import Path
from playwright.sync_api import expect, sync_playwright

url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5189').rstrip('/') + '/tests/settings-profile-v2/smoke.html'
raw = json.dumps(['sonarprefs', 2, 'windows', [['appearance.mode','light'], ['appearance.surface','edge'], ['appearance.style','echo'], ['player.style','vinyl']]]).encode()
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--disable-dev-shm-usage','--no-proxy-server'])
    page = browser.new_page(viewport={'width':1366,'height':920},locale='ru-RU',reduced_motion='reduce')
    page.route('https://**',lambda route:route.abort())
    errors=[]
    page.on('pageerror',lambda error: errors.append(str(error)))
    page.goto(url,wait_until='domcontentloaded',timeout=90000)
    picker=page.get_by_role('button',name='Открыть файл настроек',exact=True)
    dialog=page.get_by_role('dialog',name='Применить этот профиль?')
    light=re.compile(r'\blight\b')
    def upload(data):
        with page.expect_file_chooser() as choose: picker.click()
        choose.value.set_files({'name':'test.sonarprefs','mimeType':'application/octet-stream','buffer':data})
    def verify_look(active):
        if active:
            expect(page.locator('html')).to_have_class(light)
            expect(page.locator('#player .top.st-vinyl .art.vinyl')).to_be_visible()
            assert page.evaluate('fixture.style()')=='custom'
        else:
            expect(page.locator('html')).not_to_have_class(light)
            expect(page.locator('#player .top.st-standard')).to_be_visible()
        assert page.evaluate('fixture.playing()') is False
    verify_look(False)
    for key in ('Escape','button'):
        upload(raw); expect(dialog).to_be_visible()
        expect(dialog.get_by_text('Тема',exact=True)).to_be_visible()
        expect(dialog.get_by_text('Стиль плеера',exact=True)).to_be_visible()
        if key=='Escape': page.keyboard.press(key)
        else: dialog.get_by_role('button',name='Отмена',exact=True).click()
        expect(dialog).to_have_count(0)
        assert page.evaluate('fixture.calls.filter(c=>c==="apply").length')==0
        expect(picker).to_be_focused()
        assert page.evaluate('fixture.pending') == 0
    assert page.evaluate('fixture.calls.filter(c=>c==="cancel").length')==2
    reset_button=page.get_by_role('button',name='Использовать настройки аккаунта',exact=True)
    reset_button.click()
    empty=page.get_by_role('dialog',name='Использовать настройки аккаунта')
    expect(empty.get_by_role('button',name='Применить настройки',exact=True)).to_be_disabled()
    empty.get_by_role('button',name='Отмена').click()
    # The chooser was opened before a native A/B/A transition. Its notification is queued.
    with page.expect_file_chooser() as stale_v2: picker.click()
    page.evaluate('fixture.switchNativeOnly("B");fixture.switchNativeOnly("A")')
    stale_v2.value.set_files({'name':'test.sonarprefs','mimeType':'application/octet-stream','buffer':raw})
    page.wait_for_function('fixture.calls.includes("stale-preview_settings_profile_v2")')
    expect(dialog).to_have_count(0)
    reset_button.click()
    page.wait_for_function('fixture.calls.includes("stale-preview_reset_settings_profile_v2")')
    page.get_by_role('button',name='Сохранить профиль в файл',exact=True).click()
    page.wait_for_function('fixture.calls.includes("stale-save_settings_profile_v2")')
    assert page.evaluate('!fixture.pending && !fixture.calls.includes("save")')
    page.evaluate('fixture.notifyRenderer()')
    upload(raw); expect(dialog).to_be_visible()
    dialog.get_by_role('button',name='Сохранить текущие настройки').click()
    expect(dialog).to_be_visible(); verify_look(False)
    assert page.evaluate('fixture.calls.filter(c=>c==="save").length')==1
    dialog.get_by_role('button',name='Применить настройки',exact=True).click()
    expect(dialog).to_have_count(0); verify_look(True)
    page.evaluate('fixture.switchOwner("B")'); verify_look(False)
    page.evaluate('fixture.switchOwner("A")'); verify_look(True)
    page.get_by_role('button',name='Использовать настройки аккаунта',exact=True).click()
    reset=page.get_by_role('dialog',name='Использовать настройки аккаунта')
    expect(reset).to_be_visible(); reset.get_by_role('button',name='Применить настройки',exact=True).click()
    expect(reset).to_have_count(0); verify_look(False)
    upload(raw); expect(dialog).to_be_visible()
    page.evaluate('fixture.switchOwner("B")'); expect(dialog).to_have_count(0)
    assert page.evaluate('fixture.calls.filter(c=>c==="apply").length')==2
    upload(raw); expect(dialog).to_be_visible()
    page.evaluate('fixture.delay=true')
    dialog.get_by_role('button',name='Применить настройки',exact=True).click()
    page.wait_for_function('fixture.canRelease')
    page.keyboard.press('Escape')
    expect(dialog).to_be_visible()
    # Real pointer outside native dialog: pending apply must not dismiss or
    # pass through to the page. Tab cannot leave the modal.
    page.mouse.click(2, 2)
    expect(dialog).to_be_visible()
    assert page.evaluate('!!document.querySelector("dialog:modal")')
    page.evaluate('fixture.switchOwner("A");fixture.release()'); expect(dialog).to_have_count(0); verify_look(False)
    copy = page.get_by_role('button',name='Скопировать короткий пресет')
    page.evaluate('fixture.delayCopy=true')
    copy.click(); page.wait_for_function('fixture.canReleaseCopy')
    page.evaluate('fixture.switchOwner("B"); fixture.switchOwner("A"); fixture.releaseCopy()')
    page.evaluate('new Promise(resolve=>setTimeout(resolve,0))')
    assert page.evaluate('fixture.clipboard')=='', 'old account snapshot reached clipboard after A/B/A'
    page.evaluate('fixture.delayCopy=false')
    # Native completed A/B/A; its notification is still queued for the webview.
    page.evaluate('fixture.switchNativeOnly("B"); fixture.switchNativeOnly("A")')
    copy.click()
    page.evaluate('new Promise(resolve=>setTimeout(resolve,0))')
    assert page.evaluate('fixture.clipboard')=='', 'native generation changed unseen; preset copied under a different session'
    page.evaluate('fixture.notifyRenderer()')
    copy.click()
    page.wait_for_function('fixture.clipboard.startsWith("https://try-sonar.ru/settings-share/#v1.windows.")')
    upload(b'v1.windows.mode=focus\r\n')
    legacy=page.get_by_role('alertdialog',name='Применить этот профиль?')
    expect(legacy).to_be_visible(); legacy.get_by_role('button',name='Отмена').click()
    assert page.evaluate('!fixture.calls.includes("legacy-apply") && !fixture.calls.some(c=>Array.isArray(c))')
    # File chooser belongs to its opener, not to the session present when Files returns.
    with page.expect_file_chooser() as stale: picker.click()
    page.evaluate('fixture.switchOwner("B");fixture.switchOwner("A")')
    stale.value.set_files({'name':'test.sonarprefs','mimeType':'application/octet-stream','buffer':raw})
    expect(dialog).to_have_count(0)
    upload(b'v1.windows.lyricsMode=lines')
    expect(legacy).to_be_visible(); legacy.get_by_role('button',name='Применить',exact=True).click()
    page.wait_for_function('fixture.calls.includes("legacy-apply")')
    assert page.evaluate('fixture.bootWithQueueOverride()')==['snapshot-load']
    shelves=page.evaluate('fixture.localCollections()')
    assert shelves=={'normalStyle':['Account theme'],'style':['Imported theme','New local theme','Second local theme'],
                     'normalEq':['Account curve'],'eq':['Imported curve','New local curve'],
                     'fixed':'notch','original':'compact','writes':['tabs.titlebar_switched']}, shelves
    # Отдельный запуск после сценария со сменой аккаунта в нативном окне.
    page.reload(wait_until='domcontentloaded')
    page.get_by_role('button',name='На другие устройства',exact=True).click()
    page.wait_for_function('fixture.calls.includes("portable")')
    upload((Path(__file__).resolve().parents[3]/'shared/studio/portable-profile.json').read_bytes())
    expect(dialog.get_by_text('x.future.mode',exact=True)).to_be_visible()
    expect(dialog.get_by_text('Сохранится для других устройств',exact=True)).to_be_visible()
    page.keyboard.press('Escape')
    expect(dialog).to_have_count(0)
    page.get_by_role('button',name='Отменить применение профиля',exact=True).click()
    expect(dialog).to_be_visible()
    assert page.evaluate('fixture.calls.includes("undo-preview")')
    page.keyboard.press('Escape')
    assert not errors, errors
    print('PASS: actual Windows profile entry, cancellation without apply, backup, light/vinyl live, no playback, A/B/A, reset and late result isolation, V1 confirmation and stale clipboard rejection.')
    browser.close()
