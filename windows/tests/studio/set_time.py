"""Длительность сета с подставными профилями и без Tauri, сети или аудио."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != "127.0.0.1":
    raise ValueError("нужен локальный стенд")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce")
    page.set_default_timeout(16000)
    page.set_default_navigation_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    dialog = page.get_by_role("dialog")

    def load(params=""):
        page.goto(base+"/tests/studio/set.html?"+params, wait_until="domcontentloaded")
        trigger.click()
        dialog.wait_for()
        if not any(k in params for k in ('wait','delay','unknown','error','huge')):
            dialog.locator("li").first.wait_for()

    def shot(name):
        dialog.evaluate("async () => { await document.fonts.ready; await new Promise(requestAnimationFrame) }")
        page.screenshot(path=out/(name+".png"), animations="disabled")
        return dialog.locator("li").count()

    trigger = page.locator('button.tool.plain').filter(has=page.locator('.i-waveform')).first
    options = dialog.locator('.pills').first.locator('button')
    save = dialog.locator('footer button').nth(1)
    play = dialog.locator('footer button').last

    def target(index):
        options.nth(index).click()
        dialog.locator('.time').wait_for()
        assert options.nth(index).get_attribute('aria-pressed') == 'true'
        timed = page.evaluate('audit.setBuilder.timed')
        refs = [row['ref'] for row in timed['rows']]
        assert len(refs) == len(set(refs)) == dialog.locator("li").count()
        assert timed['remainingMs'] >= 0
        assert timed['durationMs'] + timed['remainingMs'] == [20,45,90][index]*60000
        assert abs(timed['durationMs'] + timed['skippedMs'] + timed['overlapMs'] - timed['tempoMs'] - timed['dryMs']) < .1
        assert page.evaluate('audit.calls.writes.filter(([k])=>k.startsWith("audio."))') == []
        assert dialog.evaluate('el=>el.scrollWidth <= el.clientWidth+1')
        print('target', [20,45,90][index], 'tracks', len(refs), dialog.locator('.time').inner_text().replace('\n', ' | '))
        return timed

    load()
    assert options.count() == 3 and shot('default') == 16
    timed = target(0)
    assert timed['durationMs'] == 1140000 and timed['skippedMs'] == 24000
    assert timed['nextMs'] == 1300000 and timed['overlapMs'] == 96000
    assert 'Ещё один трек даст 21:40, на 1:40 дольше цели.' in dialog.locator('.time').inner_text()
    assert shot('classic') == 7
    timed = target(2)
    assert shot('ninety') == 33
    assert timed['durationMs'] == 5300000
    ordered = [row['ref'] for row in timed['rows']]
    save.click()
    dialog.wait_for(state='detached')
    assert page.evaluate('audit.calls.saved') == [ordered]
    assert page.evaluate('audit.calls.plays') == []
    print('ordered playlist reached createPlaylist')
    load('theme=sonar&mode=light')
    timed = target(1)
    assert timed['nextMs'] == 2740000 and timed['durationMs'] == 2580000
    assert shot('sonar') == 16
    ordered = [row['ref'] for row in timed['rows']]
    if play.is_enabled():
        play.click()
        dialog.wait_for(state='detached')
        assert page.evaluate('audit.calls.plays') == [ordered]
        assert page.evaluate('audit.calls.writes.filter(([k])=>k.startsWith("audio."))') == [['audio.blend', True]]
        print('ordered set reached playList')
    else:
        print('play unavailable under current local access rules')
    load('own&none&n=10')
    assert target(0)['durationMs'] == 1134000
    page.evaluate('''async () => {
        const {api}=await import('/src/lib/api.ts')
        api.trackSound=async()=>({rate:.5, linked:false, pitch:0, reverb:0, eq:null})
    }''')
    if play.is_enabled():
        play.click()
        dialog.locator('.time').wait_for()
        assert page.evaluate('audit.calls.plays') == []
        assert page.evaluate('audit.calls.writes.filter(([k])=>k.startsWith("audio."))') == []
        assert page.evaluate('audit.setBuilder.timed.durationMs') == 1056000
        assert shot('changed-speed') == 5
        play.click()
        dialog.wait_for(state='detached')
        assert page.evaluate('audit.calls.plays') == [['sc:'+str(i) for i in range(1,6)]]
        print('changed speed confirmed separately before playback')
    load('rate=1.25&own&none&n=2000')
    timed = target(0)
    assert page.evaluate('audit.calls.requests') == 100
    assert page.evaluate('audit.setBuilder.cut') == 1900
    assert timed['durationMs'] == 1194000 and timed['fallbacks'] == 8
    assert shot('uncached') == 9
    assert page.evaluate('audit.calls.reads') == 1
    target(1)
    assert page.evaluate('audit.calls.reads') == 1
    print('2000 rows, 100 analysis requests, one saved speed read across two lengths')
    load('rate=1.25&once&none&n=2')
    assert target(0)['durationMs'] == 318000
    load('wait&n=6')
    options.nth(0).click()
    assert play.is_disabled() and save.is_disabled()
    page.evaluate('audit.release()')
    dialog.locator('.time').wait_for()
    load('own&delay')
    options.nth(0).click()
    options.nth(2).click()
    page.evaluate('audit.release()')
    dialog.locator('.time').wait_for()
    assert page.evaluate('audit.setBuilder.minutes') == 90
    assert page.evaluate('audit.setBuilder.timed.durationMs + audit.setBuilder.timed.remainingMs') == 5400000
    load('own&delay')
    options.nth(2).click()
    page.evaluate('audit.account();audit.release()')
    dialog.wait_for(state='detached')
    assert page.evaluate('audit.setBuilder.timed') is None
    print('late profile after target or session change ignored')
    for mode in ['unknown', 'error', 'huge']:
        load(mode)
        options.nth(0).click()
        dialog.get_by_role('status').wait_for()
        assert play.is_disabled() and save.is_disabled()
        assert shot(mode) == 0
        print(mode, dialog.get_by_role('status').inner_text())
    for i,(width,height,lang) in enumerate([(1240,790,'uk'),(1340,1240,'es'),(1920,1080,'pl'),(390,760,'de'),(1280,720,'en')]):
        page.set_viewport_size({'width':width,'height':height})
        load('lang='+lang+'&n=26&theme='+('sonar' if i%2 else 'classic'))
        if lang == 'de':
            page.evaluate("document.documentElement.style.setProperty('--fs', '1.25')")
        target(1)
        assert 'Кривая' not in dialog.inner_text()
        assert all(b.evaluate('el=>el.scrollWidth<=el.clientWidth+1') for b in dialog.locator('button').all())
        assert play.evaluate('el => el.getBoundingClientRect().bottom <= window.innerHeight')
        shot(lang)
        dialog.locator('li').last.scroll_into_view_if_needed()
        assert dialog.locator('li').last.evaluate('el=>el.getBoundingClientRect().bottom <= window.innerHeight')
        if lang == 'de':
            shot('de-last')
        page.keyboard.press('Escape')
        dialog.wait_for(state='detached')
    assert not errors, errors
    print('six languages and two themes, no page errors')
    browser.close()
