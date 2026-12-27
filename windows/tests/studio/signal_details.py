"""I05. Оба входа, реальный диалог и контролируемые данные декодера без загрузки музыки."""
import os, sys
from pathlib import Path
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=45000)
    page.evaluate("""async () => {
        studio.setup()
        const p = fixture.player
        p.quality = 'FLAC'
        const el = new Audio()
        p.audio = el
        p.rateSource = { el, ref:p.current.ref }
        p.streamInfo = {kind:'file', signal:{cached:false,container:'FLAC',service:'ym',requestedKbps:1411}}
        p.via = {service:'ym',from:'sc',ref:'ym:2',reason:'failed'}
        const {router} = await import('/src/app/router.svelte.ts')
        router.go('player')
    }""")
    dialog = page.locator('dialog.signal')
    button = page.locator('.times .quality')
    button.click()
    dialog.get_by_text('Максимальное',exact=True).wait_for()
    assert 'Яндекс Музыка' in dialog.inner_text()
    assert 'Нет данных' in dialog.inner_text()
    dialog.screenshot(path=out/'signal.png')
    page.keyboard.press('Escape')
    dialog.wait_for(state='detached')
    assert button.evaluate('b=>b===document.activeElement'), page.evaluate('document.activeElement.outerHTML.slice(0,140)')
    page.evaluate("""async () => {
        const {router} = await import('/src/app/router.svelte.ts')
        router.go('home')
        const p = fixture.player
        p.quality='AAC · кэш'; p.via=null
        p.streamInfo = {kind:'file',signal:{cached:true,container:'MP4'}}
    }""")
    page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
    page.locator('.g-btn.more').first.click()
    page.get_by_text('Что реально играет',exact=True).last.click()
    dialog.get_by_text('Из кэша',exact=True).wait_for()
    assert 'Запрошенное качество' not in dialog.inner_text()
    assert 'MP4' in dialog.inner_text()
    for lang in ['en','de','pl','es','uk','ru']:
        page.evaluate("l=>fixture.settings.set('general.language',l)",lang)
        page.wait_for_timeout(240)
        assert dialog.evaluate("e=>e.scrollWidth<=e.clientWidth+1 && [...e.querySelectorAll('dl div')].every(d=>d.scrollWidth<=d.clientWidth+1)")
    page.evaluate("fixture.player.rateSource = null")
    dialog.locator('p').wait_for()
    assert 'MP4' not in dialog.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='detached')
    assert page.locator('.g-btn.more').first.is_visible()
    assert not errors,errors
    print('I05 · page and full player menu, fallback, cache, 6 languages, stale deck, Escape')
    browser.close()
