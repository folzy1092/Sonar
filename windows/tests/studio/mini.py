"""T03. Настоящее мини-окно, тестовый канал событий Tauri."""
import os, sys
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':340,'height':64}, reduced_motion='reduce')
    page.set_default_timeout(6000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/mini.html', wait_until='commit')
    expect(page.locator('.meta b')).to_have_text('Линия прилива',timeout=30000)
    page.evaluate("document.fonts.ready")
    button = lambda label: page.get_by_role('button',name=label,exact=True)
    pin = button('Поверх других окон')
    expect(pin).to_have_attribute('aria-pressed','true')
    expect(page.locator('.following')).to_contain_text('Дом у воды')
    page.screenshot(path=out/'compact.png')
    pin.click()
    expect(pin).to_have_attribute('aria-pressed','false')
    page.evaluate('window.failPin=true')
    pin.click()
    expect(page.locator('.failed')).to_be_visible()
    expect(pin).to_have_attribute('aria-pressed','false')
    page.evaluate('window.failPin=false')
    pin.click()
    expect(pin).to_have_attribute('aria-pressed','true')
    assert page.evaluate('miniCheck.pins') == [False,True]
    for name in ['Назад','Пауза','Вперёд','В Любимые']:
        button(name).click()
    assert page.evaluate('miniCheck.commands') == ['prev','toggle','next','like']
    page.evaluate("""() => {
      const s = miniCheck.state
      s.title = s.title.repeat(12)
      s.artist = s.artist.repeat(18)
      s.next = s.next.repeat(10)
      return miniCheck.send()
    }""")
    for w,h in [(340,64),(340,300),(680,128),(900,300)]:
        page.set_viewport_size({'width':w,'height':h})
        page.evaluate('new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))')
        assert page.evaluate("""() => [...document.querySelectorAll('button,.meta')].every(x=>{
          const r = x.getBoundingClientRect()
          return r.x>=-1 && r.y>=-1 && r.right<=innerWidth+1 && r.bottom<=innerHeight+1 && r.width>0
        })"""), (w,h)
        page.screenshot(path=out/f'long-{w}-{h}.png')
    page.evaluate('() => {miniCheck.state.next = null;return miniCheck.send()}')
    expect(page.locator('.following')).to_have_count(0)
    assert not errors, errors
    browser.close()
    print('T03 · next, four commands, pin success/failure, 4 sizes OK')
