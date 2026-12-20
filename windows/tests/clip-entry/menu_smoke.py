"""Exercise the real FullPlayer's menu in Chromium; iframe is an off-network test provider."""
import os
import re
from playwright.sync_api import sync_playwright, expect

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187/tests/clip-entry/smoke.html')
FIXTURE = '''<button>Official controls stand-in</button><script>
  const send = (o) => parent.postMessage(JSON.stringify(o), '*');
  window.addEventListener('message', e => {
    const m = JSON.parse(e.data);
    if (m.event === 'listening') send({event:'onReady'});
    if (m.func === 'playVideo') send(location.pathname.endsWith('00000000000') ?
      {event:'onError',info:101} : {event:'onStateChange',info:1});
    if (m.func === 'pauseVideo') send({event:'onStateChange',info:2});
  });
</script>'''

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=[
        '--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--disable-webgl'])
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761})
    page.set_default_timeout(10000)
    page.route('https://**', lambda route: route.abort())
    page.route('https://www.youtube-nocookie.com/embed/**',
               lambda route: route.fulfill(content_type='text/html', body=FIXTURE))
    page.goto(URL, wait_until='domcontentloaded')
    page.wait_for_function('!!window.fixture')
    page.evaluate("""async () => {
      const {api} = await import('/src/lib/api.ts'); api.clipSearch=async()=>({items:[]});
      window.clips = (await import('/src/lib/clips/session.svelte.ts')).clips;
      await import('/src/app.css');
    }""")
    toggle = page.get_by_role('button', name='Клипы', exact=True)
    toggle.click()
    page.get_by_role('button', name='Прямая ссылка', exact=True).click()
    page.get_by_role('textbox', name='Ссылка на YouTube').fill('youtu.be/abcdefghijk')
    page.get_by_role('button', name='Включить в плеере', exact=True).click()
    page.wait_for_function('clips.driving')
    frame = page.locator('iframe')
    assert frame.evaluate('e => e.allowFullscreen && /(?:^|; )fullscreen(?:;|$)/.test(e.allow)')
    assert frame.evaluate("e => !new URL(e.src).searchParams.has('cc_load_policy')")
    assert frame.evaluate("e => e.referrerPolicy === 'strict-origin-when-cross-origin'")
    toggle.click()
    menu = page.get_by_role('menu', name='Клип', exact=True)
    expect(menu).to_be_visible()
    source = menu.locator('.src')
    expect(source).to_have_text('YouTube')
    assert source.evaluate('e => getComputedStyle(e).color === getComputedStyle(e.querySelector("b")).color')
    if page.evaluate('document.fullscreenEnabled'):
        expect(menu.get_by_text('Во весь экран — кнопкой в плеере YouTube')).to_be_visible()
    expect(menu.get_by_role('menuitem', name='Открыть на YouTube')).to_have_count(0)
    menu.get_by_role('menuitem', name='Позже на 0,5 с').click()
    reset = menu.get_by_role('menuitem', name='Сбросить'); expect(reset).to_be_visible(); reset.click()
    expect(reset).to_have_count(0)
    menu.get_by_role('menuitem', name='Прямая ссылка').click()
    link = menu.get_by_role('textbox', name='Ссылка на YouTube'); expect(link).to_be_focused()
    link.fill('youtube.com/watch?v=sFG_1BkjmTw'); link.press('Enter')
    expect(menu).to_have_count(0)
    expect(frame).to_have_attribute('src', re.compile(r'/embed/sFG_1BkjmTw\?'))
    page.wait_for_function('clips.driving')
    assert page.evaluate('fixture.opened') == []
    toggle.click()
    menu.get_by_role('menuitem',name='Прямая ссылка').click()
    link.fill('youtube.com/watch?v=00000000000'); link.press('Enter')
    expect(page.get_by_text('Автор запретил показывать это видео в приложениях')).to_be_visible()
    assert page.evaluate('!clips.driving && fixture.opened.length===0')
    page.get_by_role('button',name='Открыть на YouTube',exact=True).click()
    assert page.evaluate('fixture.opened') == ['https://www.youtube.com/watch?v=00000000000']
    toggle.click()
    menu.get_by_role('menuitem',name='Вернуться к треку',exact=True).click()
    expect(menu).to_have_count(0); expect(frame).to_have_count(0)
    assert page.evaluate('clips.enabled && !clips.driving')
    browser.close()
print('PASS: ClipMenu groups, exact URL via menu, native fullscreen permissions and no forced CC, offset/reset, embed rejection and explicit fallback, back to track')
