"""Regression: search stays reachable at large scale, delayed reveal cannot steal focus, OS writes await confirmation."""
import os
from pathlib import Path
from playwright.sync_api import sync_playwright,expect
from interactions import seed,page_button

def test(browser, attempt):
    p=browser.new_page(viewport={'width':1366,'height':768},locale='ru-RU',reduced_motion='reduce')
    p.set_default_timeout(15000)
    seed(p)
    page_button(p,'Общее').click()
    p.evaluate("""()=>{fixture.api.setAutostart=on=>new Promise((resolve,reject)=>{window.native={on,resolve,reject}})}""")
    auto=p.get_by_role('switch',name='Автозапуск',exact=False)
    auto.click()
    p.wait_for_function('!!window.native')
    before={'pending-disabled':auto.is_disabled(),'untouched':not p.evaluate("fixture.settings.get('system.autostart')")}
    page_button(p,'Аудио').click()
    page_button(p,'Общее').click()
    before['remount-pending']=auto.is_disabled()
    p.evaluate("native.reject(new Error('synthetic registry refusal'))")
    expect(auto).to_be_enabled()
    before['failed-untouched']=not p.evaluate("fixture.settings.get('system.autostart')")
    before['failed-off']=auto.get_attribute('aria-checked')=='false'
    p.set_viewport_size({'width':533,'height':512})
    search=p.get_by_role('searchbox',name='Поиск по настройкам',include_hidden=True)
    before['narrow-search']=search.is_visible()
    if shots: p.screenshot(path=str(shots/f'settings-533-{attempt}.png'))
    print(attempt,before,flush=True)
    if os.getenv('SONAR_BASELINE'):
        p.close();return before
    assert all(before.values()),before
    auto.click()
    p.evaluate('()=>{window.registry=native.on;native.resolve()}')
    expect(auto).to_have_attribute('aria-checked','true')
    assert p.evaluate("fixture.settings.get('system.autostart')")
    # A click through the real result expands the hidden group. Tab starts at this row.
    search.fill('SoundCloud в качестве Яндекса')
    p.locator('.panel.open .hit').first.click()
    target=p.get_by_role('switch',name='SoundCloud в качестве Яндекса',exact=False)
    expect(target).to_be_focused()
    expect(p.locator('.panel.open [data-more] .head')).to_have_attribute('aria-expanded','true')
    # Escape cancels a recording without changing the shortcut or closing its settings page.
    page_button(p,'Клавиши').click()
    key=p.locator('.panel.open [data-hotkey] button.combo').first
    value=key.locator('kbd').all_text_contents()
    key.click();expect(key).to_contain_text('Нажми клавиши')
    p.keyboard.press('Escape')
    expect(key.locator('.wait')).to_have_count(0)
    assert key.locator('kbd').all_text_contents()==value
    assert p.locator('.panel.open').count()==1
    # Search for a conditional value never enables its prerequisite silently.
    p.evaluate("fixture.settings.set('appearance.glass',false)")
    search.fill('Непрозрачность')
    p.locator('.panel.open .hit').filter(has_text='Интерфейс').first.click()
    glass=p.locator('.panel.open .scroll button[role=switch]').filter(has=p.get_by_text('Прозрачность',exact=True))
    expect(glass).to_be_focused()
    expect(glass).to_have_attribute('aria-checked','false')
    # A pending jump to audio must not refocus after leaving the panel.
    page_button(p,'Общее').click()
    search.fill('SoundCloud в качестве Яндекса')
    p.locator('.panel.open .hit').first.evaluate("b=>{b.click();queueMicrotask(()=>sp.close())}")
    p.wait_for_timeout(450)
    assert p.locator('.panel.open').count()==0
    assert not p.evaluate("!!document.activeElement?.closest('.panel')")
    # Reopen through the actual gear and run each closing animation to its end.
    # Assert input is unavailable immediately, and no panel shade remains.
    for system, enabled in [('no-preference',True),('reduce',True),('no-preference',False)]:
        p.emulate_media(reduced_motion=system)
        p.evaluate("on=>fixture.settings.set('appearance.animations',on)",enabled)
        gear=p.locator('.shell [data-onboard-tip~="settings"]').filter(visible=True).first
        gear.click()
        panel=p.locator('aside.panel')
        panel.evaluate("async e=>{await Promise.allSettled(e.getAnimations().map(a=>a.finished))}")
        p.keyboard.press('Escape')
        expect(panel).to_have_attribute('inert','')
        actual=panel.evaluate("""async e=>{const before=getComputedStyle(e).transform;
             await Promise.allSettled(e.getAnimations().map(a=>a.finished));
             const s=getComputedStyle(e);return [before,s.opacity,s.pointerEvents,document.activeElement?.closest('.panel')!==null]}""")
        assert actual[1:]==['0','none',False],actual
        if system=='reduce' or not enabled:assert actual[0]=='none',actual
        expect(gear).to_be_focused()
    p.close()
    return before

if __name__=='__main__':
    shots=Path(os.environ['SONAR_SHOTS']) if os.environ.get('SONAR_SHOTS') else None
    if shots:shots.mkdir(parents=True,exist_ok=True)
    with sync_playwright() as pw:
        browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--disable-dev-shm-usage'])
        for i in range(3): test(browser,i+1)
        browser.close()
