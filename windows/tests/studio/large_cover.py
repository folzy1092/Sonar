"""I01. Крупная обложка, пауза и восстановление вида на локальных данных."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(45000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e: (errors.append(str(e)),print('pageerror',e)))
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    run = page.evaluate
    run("studio.setup()")
    page.locator('.player-slot').get_by_role('button', name='Полноэкранный плеер').click()
    fs = page.locator('.fs')
    fs.locator('.art img.loaded').wait_for()
    enter = fs.locator('.large-cover')
    assert enter.is_visible(), 'I01: нет входа в режим крупной обложки'
    state = '() => [fixture.lyrics.view, fixture.player.pos, fixture.player.positionMs, fixture.player.order]'
    sizes = [(1280,720), (1340,1240), (1240,800), (1920,1080), (800,650), (360,740)]
    for i, (width, height) in enumerate(sizes):
        lang = ['ru','uk','pl','de','en','es'][i]
        view = ['cover','both','lyrics'][i%3]
        page.set_viewport_size({'width':width,'height':height})
        run("""([index, lang, view]) => {
          fixture.lyrics.view = view
          fixture.settings.set('general.language', lang)
          const {tracks} = fixture.player
          if (index) tracks[0].cover_url = index === 5 ? null : tracks[index].cover_url
          if (index === 3) tracks[0].title = tracks[36].title
          document.querySelector('.fs').style.setProperty('--fs',index >= 3 ? '2' : '1')
          fixture.player.playing = true
        }""", [i, lang, view])
        before = run(state)
        enter.focus()
        page.keyboard.press('Enter')
        pause = fs.locator('.quiet-player button.play')
        pause.wait_for(timeout=4000)
        if i == 0:
            page.mouse.move(100,170)
            page.wait_for_timeout(2900)
            assert pause.get_attribute('aria-label') == 'Пауза'
        assert pause.evaluate("node => !node.closest('[inert]') && node === document.activeElement")
        assert fs.locator('footer:visible').count() == 0
        art = fs.locator('.quiet-player .art')
        box = art.bounding_box()
        assert abs(box['width']-box['height']) < 1 and box['width'] >= min(width-34, 320), box
        assert box['y'] >= 0 and box['x'] >= 0
        b = pause.bounding_box()
        assert b['y'] + b['height'] <= height and b['x'] + b['width'] <= width, b
        assert enter.count() == 0
        page.screenshot(path=out/f'{width}-{lang}.png', animations='disabled')
        page.keyboard.press('Enter')
        page.wait_for_function('!fixture.player.playing', timeout=4000)
        if i%3 == 0:
            page.keyboard.press('Escape')
        elif i%3 == 1:
            art.click()
        else:
            fs.locator('.restore-controls').click()
        enter.wait_for(timeout=4000)
        assert enter.evaluate('node => node === document.activeElement')
        assert before == run(state)
        assert fs.locator('footer').is_visible()
        print(lang, view, width, height, round(box['width']))
    assert not errors, errors
    browser.close()
