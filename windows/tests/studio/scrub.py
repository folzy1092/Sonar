"""Настоящий SeekBar и перехват команды перемотки в тестовом транспорте."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
base = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274').rstrip('/')
assert urlsplit(base).hostname in {'127.0.0.1','localhost','::1'}
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='reduce')
    page.set_default_timeout(90000)
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate('studio.setup()')
    page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
    bar = page.locator('.fs .seek input[type=range]').first
    bar.wait_for()
    page.evaluate('document.fonts.ready')
    # Во время входа полноэкранного плеера масштаб меняет фактическую область захвата.
    bar.click(trial=True)
    bar.evaluate("""async el => {
        const motion = document.getAnimations().filter(a =>
            a.effect?.target?.contains?.(el) && Number.isFinite(a.effect.getTiming().iterations))
        await Promise.allSettled(motion.map(a => a.finished))
    }""")
    box = bar.bounding_box()
    x,y = box['x'] + box['width'] * .33, box['y'] + box['height']/2
    duration = float(bar.get_attribute('max'))
    print('Длительность и ширина',duration,box)
    def seeks():
        return page.evaluate("fixture.music.filter(n=>typeof n==='number')")
    for gap,divisor in [(0,1),(52,4),(86,10)]:
        page.evaluate('fixture.music.length=0')
        page.mouse.move(x,y)
        page.mouse.down()
        page.mouse.move(x,y-gap)
        page.mouse.move(x+box['width']*.2,y-gap,steps=6)
        assert not seeks()
        if gap==86:
            page.screenshot(path=out/'scrub.png')
        page.mouse.up()
        actual=seeks()
        print('Отступ',gap,'команды',actual)
        assert len(actual)==1 and abs(actual[0]/duration - (.33+.2/divisor))<.012,(gap,duration,actual)
    for action in ['Escape','skip','duplicate','blur']:
        page.evaluate('fixture.music.length=0')
        page.mouse.move(x,y)
        page.mouse.down()
        page.mouse.move(x+30,y-91)
        if action=='Escape':
            page.keyboard.press(action)
        if action=='skip':
            page.evaluate('fixture.player.pos++')
        if action=='duplicate':
            page.evaluate('fixture.player.entryIds = fixture.player.tracks.map((_, i) => 2000+i)')
        if action=='blur':
            page.evaluate("window.dispatchEvent(new Event('blur'))")
        page.mouse.up()
        assert not seeks(),(action,seeks())
        assert bar.is_visible()
    bar.press('ArrowRight')
    assert len(seeks())==1
    assert not errors,errors
    browser.close()
