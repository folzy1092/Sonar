"""I01. Обычный плеер сохраняет управление во всех раскладках без отдельного режима обложки."""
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
    removed = fs.locator('.large-cover, .quiet-player, .restore-controls')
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
        pause = fs.locator('footer button.play')
        pause.wait_for(timeout=4000)
        assert removed.count() == 0
        assert fs.locator('header .show-queue').is_visible()
        if view == 'cover':
            fs.locator('.col > .art').wait_for(timeout=4000)
        pause.focus()
        assert pause.evaluate("node => !node.closest('[inert]') && node === document.activeElement")
        page.screenshot(path=out/f'{width}-{lang}.png', animations='disabled')
        page.keyboard.press('Enter')
        page.wait_for_function('!fixture.player.playing', timeout=4000)
        assert before == run(state)
        assert fs.locator('footer').is_visible()
        print(lang, view, width, height)
    assert not errors, errors
    browser.close()
