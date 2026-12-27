"""Настройки Windows. Проверки локальных статусов и поиска на синтетических ответах."""
import os
from playwright.sync_api import expect, sync_playwright
from urllib.parse import urlsplit

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5188').rstrip('/') + '/tests/service-stats/fixture.html'
assert urlsplit(base).hostname == '127.0.0.1'
origin = base.split('/tests/',1)[0]
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--disable-gpu'])
    page = browser.new_page(viewport={'width':1280,'height':720}, locale='ru-RU', reduced_motion='reduce')
    page.route('**/*', lambda route: route.continue_() if route.request.url.startswith((origin+'/', 'data:', 'blob:')) else route.abort())
    page.set_default_navigation_timeout(90000)
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    cards = page.locator('.svc')
    sc, ym, yt, sp = [cards.nth(i) for i in range(4)]

    def visit(state):
        page.goto(base+'?state='+state)
        page.wait_for_function("!!window.fixture")
        page.evaluate("fixture.theme(false,[72,20,23],'classic','ru')")
        expect(cards).to_have_count(4)

    def button(root, name):
        return root.get_by_role('button',name=name,exact=True)

    def check(rows, delay=False):
        page.evaluate('a => fixture.checks(...a)',[rows, delay])
        page.locator('.check .run').click()
        if delay: page.wait_for_function('fixture.ready()')

    page.goto(base.replace('fixture.html','login-code.html'))
    button(ym,'Войти через Яндекс').click()
    expect(ym.locator('.code')).to_have_text('ABC-123')
    reopen = button(ym,'Открыть страницу снова')
    cancel = button(ym,'Отмена')
    # Клик до обновления DOM тоже не должен уйти в open_url.
    reopen.evaluate('el=>{fixture.offline(true);el.click()}')
    expect(reopen).to_be_disabled(timeout=1000)
    expect(cancel).to_be_enabled()
    assert page.evaluate('fixture.calls') == []
    page.evaluate('fixture.offline(false)')
    reopen.press('Enter')
    expect(page.locator('.toast')).to_have_text('Не получилось открыть ссылку')
    page.evaluate('fixture.offline(true)')
    cancel.press('Enter')
    expect(ym.locator('.device')).to_have_count(0)
    assert page.evaluate('fixture.calls') == ['open_url','cancel_login']
    assert not errors, errors
    visit('loading')
    expect(ym).to_contain_text('Загрузка…')
    assert ym.locator('button:enabled').count() == 0
    page.evaluate('fixture.reply()')
    expect(ym).to_contain_text('Listener')
    visit('error')
    expect(ym).to_contain_text('Не удалось проверить')
    button(page,'Повторить').click()
    expect(ym).to_contain_text('Listener')

    visit('healthy')
    expect(cards.locator('button')).to_have_count(4)
    page.add_style_tag(content='*,html {transition: none !important}')
    for light, cover, surface in [(False,[72,20,23],'classic'),(True,[24,52,135],'signal')]:
        page.evaluate('a=>fixture.theme(...a)',[light,cover,surface,'ru'])
        ratios = sc.evaluate('''el=>{
            const ctx=document.createElement('canvas').getContext('2d')
            function lum(){
                const rgb=ctx.getImageData(0,0,1,1).data.slice(0,3)
                return Array.from(rgb, v=>v/255).reduce((sum,c,i)=>
                    sum+[0.2126,0.7152,0.0722][i]*(c<=0.04045?c/12.92:((c+0.055)/1.055)**2.4),0)
            }
            function ratio(child, previous=false){
                ctx.clearRect(0,0,1,1)
                for(let item of [document.documentElement,document.body,el,child]){
                    ctx.fillStyle=getComputedStyle(item).backgroundColor
                    ctx.fillRect(0,0,1,1)
                }
                const bg=lum()
                const style=getComputedStyle(child)
                ctx.fillStyle=previous?style.getPropertyValue('--text-3'):style.color
                ctx.fillRect(0,0,1,1)
                const fg=lum()
                return (Math.max(fg,bg)+0.05)/(Math.min(fg,bg)+0.05)
            }
            return [ratio(el.querySelector('p'),true),ratio(el.querySelector('p')),ratio(el.querySelector('button'))]
        }''')
        print(surface,'old/new account, manage contrast',[round(v,2) for v in ratios])
        assert min(ratios[1:])>=4.5
    button(sc,'Управлять').focus()
    page.keyboard.press('Enter')
    for label in ['Войти заново','Вручную','Другой аккаунт','Отключить']:
        page.keyboard.press('Tab')
        expect(button(sc,label)).to_be_focused()
    page.keyboard.press('Enter')
    page.wait_for_function('fixture.confirm() !== null')
    page.evaluate('fixture.answer(false)')
    assert page.evaluate('fixture.disconnectCalls()') == 0
    button(sc,'Вручную').click()
    expect(sc.locator('form')).to_be_visible()
    button(sc,'Управлять').click()
    expect(sc.locator('form')).to_have_count(0)
    check([dict(service='soundcloud',ok=True,ms=147,stream=None,error=None),
           dict(service='yandex',ok=True,ms=555,stream=True,error=None),
           dict(service='youtube',ok=False,ms=15000,stream=None,error='YouTube Music: не ответил за 15 с'),
           dict(service='spotify',ok=False,ms=101,stream=None,error='Spotify: HTTP 402')], True)
    expect(sc).to_contain_text('Проверяю…')
    page.evaluate('fixture.reply()')
    expect(sc).to_contain_text('Поиск работает. Поток не проверяли')
    expect(ym).to_contain_text('Ссылка на поток получена')
    expect(yt).to_contain_text('Сервис не ответил вовремя')
    expect(yt).to_contain_text('Listener')
    expect(button(yt,'Войти заново')).to_have_count(0)
    expect(sp).to_contain_text('Нужна подписка сервиса')
    check([dict(service='yandex',ok=False,ms=150,stream=False,error='HTTP 403'),
           dict(service='spotify',ok=True,ms=129,stream=None,error=None)])
    expect(sp).to_contain_text('Sonar ищет звук в других сервисах')
    expect(ym).to_contain_text('Поиск работает, поток не открылся')
    check([dict(service='soundcloud',ok=True,ms=234,stream=True,error=None)], True)
    button(sc,'Управлять').click()
    button(sc,'Войти заново').click()
    expect(sc).to_contain_text('New listener')
    page.evaluate('fixture.reply()')
    expect(sc).not_to_contain_text('Ссылка на поток получена')
    assert page.evaluate('fixture.loginCalls()') == 1
    # Пройти и остальные действия через реальные кнопки, не вызывая обработчики напрямую.
    button(ym,'Управлять').press('Space')
    button(ym,'Вручную').press('Enter')
    ym.locator('input').fill('fixture')
    ym.locator('input').press('Enter')
    expect(ym).to_contain_text('Manual listener')
    expect(ym.locator('form')).to_have_count(0)
    assert page.evaluate('fixture.keyCalls()') == 1
    button(yt,'Управлять').press('Enter')
    button(yt,'Другой аккаунт').press('Enter')
    page.wait_for_function('fixture.confirm() !== null')
    page.evaluate('fixture.answer(true)')
    expect(yt).to_contain_text('New listener')
    assert page.evaluate('fixture.loginCalls()') == 2
    assert page.evaluate('fixture.disconnectCalls()') == 1
    button(sp,'Управлять').press('Enter')
    button(sp,'Отключить').press('Enter')
    page.wait_for_function('fixture.confirm() !== null')
    page.evaluate('fixture.answer(true)')
    expect(sp).to_contain_text('Не подключён')
    assert page.evaluate('fixture.disconnectCalls()') == 2
    # WIN-A06. Не считать успешный вход правом на поток, а старый Plus
    # действующим после повторного входа или смены пользователя.
    visit('signed-out')
    expect(button(ym,'Войти через Яндекс')).to_be_enabled()
    expect(ym.locator('.pill')).to_have_count(0)
    visit('without')
    expect(ym.locator('.pill')).to_have_text('Без Плюса')
    expect(button(ym,'Управлять')).to_be_visible()
    visit('unknown')
    expect(ym).to_contain_text('Listener')
    expect(ym.locator('.pill')).to_have_count(0)
    expect(button(ym,'Управлять')).to_be_visible()
    visit('expired')
    expect(ym).to_contain_text('Нужно войти заново')
    expect(ym.locator('.pill')).to_have_count(0)
    button(ym,'Войти заново').press('Enter')
    expect(ym).to_contain_text('New listener')
    expect(ym).not_to_contain_text('Нужно войти заново')
    expect(ym.locator('.pill')).to_have_count(0)
    visit('healthy')
    expect(ym.locator('.pill')).to_have_text('Яндекс Плюс')
    button(ym,'Управлять').press('Enter')
    button(ym,'Другой аккаунт').press('Enter')
    page.wait_for_function('fixture.confirm() !== null')
    page.evaluate('fixture.answer(true)')
    expect(ym).to_contain_text('New listener')
    expect(ym.locator('.pill')).to_have_count(0)
    assert page.evaluate('[fixture.disconnectCalls(),fixture.loginCalls()]') == [1,1]
    print('PASS Yandex disconnected, without Plus, unknown, expired, Plus, account replacement', flush=True)
    visit('mixed')
    expect(button(sc,'Войти заново')).to_be_visible()
    expect(sc).not_to_contain_text('Подключён как')
    expect(ym).to_contain_text('Яндекс Плюс')
    expect(yt.locator('.primary')).to_be_visible()
    expect(sp).to_contain_text('Без Premium')
    manage = {'ru':'Управлять','en':'Manage','uk':'Керувати','es':'Gestionar','de':'Verwalten','pl':'Zarządzaj'}
    for width,height in [(1280,720),(1340,1240),(1240,768),(1920,1080),(388,760)]:
        page.set_viewport_size({'width':width,'height':height})
        for lang in ['ru','en','uk','es','de','pl']:
            page.evaluate("lang=>{fixture.theme(true,[24,52,135],'signal',lang); document.documentElement.style.setProperty('--fs','1.25')}",lang)
            expect(button(ym,manage[lang])).to_be_visible()
            expect(ym).to_contain_text('Lang'*20)
            assert cards.evaluate_all('els=>els.every(e=>e.scrollWidth<=e.clientWidth+1)'), (width,lang)
    page.evaluate("fixture.theme(false,[72,20,23],'classic','ru')")
    check([dict(service='spotify',ok=True,ms=101,stream=None,error=None)], True)
    page.evaluate('fixture.offline(true)')
    page.evaluate('fixture.reply()')
    expect(page.locator('.offline')).to_be_visible()
    expect(page.locator('.check .run')).to_be_disabled()
    assert cards.locator('button:enabled').count() == 0
    page.evaluate('fixture.offline(false)')
    expect(sp).not_to_contain_text('Поиск работает')
    assert not errors, errors
    print('PASS service states, keyboard, stale result, 30 layout/language combinations')
    browser.close()
