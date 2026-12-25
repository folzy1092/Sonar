"""Предпросмотр эффекта до ответа IPC, повторный выбор, ошибка и смена сессии."""
import os, re
from playwright.sync_api import sync_playwright, expect

url = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187') + '/tests/settings-preview/fixture.html'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--disable-gpu'])
    page = browser.new_page(viewport={'width':1280,'height':720},locale='ru-RU')
    page.route('https://**',lambda route:route.abort())
    errors=[]
    page.on('pageerror',lambda error: errors.append(str(error)))
    page.goto(url)
    page.wait_for_function('!!window.fixture')
    demo = page.locator('.live-demo')
    track, like, loading = [demo.locator('.set-row').nth(i) for i in range(3)]
    on = re.compile(r'\bon\b')
    def button(row, name):
        return row.get_by_role('button',name=name,exact=True)

    def profile():
        page.evaluate("""fixture.profile([['appearance.anim_track','echo'],
            ['appearance.anim_like','signal'], ['appearance.loading','color']])""")

    def finish(key, ok=True):
        page.wait_for_function("key=>fixture.pending[0]?.key===key",arg='appearance.'+key)
        page.evaluate('ok=>fixture.finish(ok)',ok)

    profile()
    expect(button(track,'Эхо')).to_have_class(on)
    button(track,'Сигнал').click()
    expect(demo.locator('.preview-stick')).to_have_attribute('data-fx-track','signal')
    expect(demo.locator('.preview-art')).to_have_class(re.compile(r'\bfx-run\b'),timeout=750)
    # Выбранный вариант, подпись и сам образец должны совпасть до ответа IPC.
    expect(button(track,'Сигнал')).to_have_class(on,timeout=800)
    expect(track).to_contain_text('Импульс и волна')
    button(track,'Грань').click()
    expect(button(track,'Грань')).to_have_class(on)
    expect(demo.locator('.preview-stick')).to_have_attribute('data-fx-track','edge')
    button(like,'Тактиль').click()
    expect(button(like,'Тактиль')).to_have_class(on)
    expect(demo.locator('.demo-heart')).to_have_class(re.compile(r'\bliked\b'))
    button(loading,'Круг').click()
    expect(button(loading,'Круг')).to_have_class(on)
    expect(demo.locator('.ld.ring')).to_be_visible(timeout=850)
    assert page.evaluate("fixture.settings.get('appearance.anim_track')") == 'echo'
    assert page.evaluate("fixture.settings.get('appearance.anim_like')") == 'signal'
    assert page.evaluate("fixture.settings.get('appearance.loading')") == 'color'
    finish('anim_track')
    page.wait_for_function("fixture.pending[0]?.value==='edge'")
    expect(button(track,'Грань')).to_have_class(on)
    finish('anim_track')
    finish('anim_like',False)
    expect(button(like,'Сигнал')).to_have_class(on)
    finish('loading')
    page.wait_for_function("fixture.settings.get('appearance.loading')==='ring'")
    expect(button(loading,'Круг')).to_have_class(on)
    # Поздний ответ из первого профиля не должен менять выделение нового.
    button(like,'Монолит').click()
    expect(button(like,'Монолит')).to_have_class(on)
    page.wait_for_function("fixture.pending.length===1")
    page.evaluate("fixture.profile([['appearance.anim_like','echo']])")
    expect(button(like,'Эхо')).to_have_class(on)
    finish('anim_like')
    expect(button(like,'Эхо')).to_have_class(on)
    # Выбор темы не должен изменять отдельные параметры из подключённого файла.
    page.evaluate("""fixture.profile([['appearance.cover_strength','medium'],['appearance.tint','duo']])""")
    look = page.locator('#look')
    button(look,'Под трек').click()
    expect(button(look,'Под трек')).to_have_attribute('aria-pressed','true')
    assert page.evaluate('fixture.pending.map(item=>item.key)') == []
    button(look,'Настроить выбранную тему').click()
    expect(button(look,'Средне')).to_have_class(on)
    expect(button(look,'Два цвета')).to_have_class(on)
    assert not page.evaluate("fixture.player.playing")
    assert not errors, errors
    print('PASS immediate sample, selection and hint, ordered replies, error rollback, profile boundary')
    browser.close()
