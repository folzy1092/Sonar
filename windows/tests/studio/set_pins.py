"""Места и повторы в сете с подставными профилями и без Tauri, сети или аудио."""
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
        if 'wait' not in params:
            dialog.locator("li").first.wait_for()

    def shot(name):
        dialog.evaluate("async () => { await document.fonts.ready; await new Promise(requestAnimationFrame) }")
        page.screenshot(path=out/(name+".png"), animations="disabled")
        return dialog.locator("li").count()

    trigger = page.locator('button.tool.plain').filter(has=page.locator('.i-waveform')).first
    options = dialog.locator('.pills').first.locator('button')
    save = dialog.locator('footer button').nth(1)
    play = dialog.locator('footer button').last

    pins = dialog.locator('.pin')
    rebuild = dialog.locator('button.rebuild')

    def order():
        return page.evaluate('audit.setBuilder.rows.map(row => row.track.item_id)')

    def fixed():
        return [i+1 for i, el in enumerate(pins.all()) if el.get_attribute('aria-pressed') == 'true']

    def choose(i):
        options.nth(i).click()
        if i >= 0:
            dialog.locator('.time').wait_for()
            assert page.evaluate('audit.setBuilder.timed.remainingMs >= 0')

    def ends():
        pins.first.focus()
        pins.first.press('End')
        assert pins.last.evaluate('el=>el === document.activeElement')
        assert pins.last.evaluate("""el=>{
          const row = el.closest('li').getBoundingClientRect()
          const list = el.closest('ol').getBoundingClientRect()
          return row.top>=Math.max(list.top,0)-1 && row.bottom<=Math.min(list.bottom,innerHeight)+1
        }""")
        pins.last.press('ArrowUp')
        assert pins.nth(-2).evaluate('el=>el === document.activeElement')
        pins.nth(-2).press('Home')
        assert pins.first.evaluate('el=>el === document.activeElement')

    load('n=8&adjacent&queue')
    queue = page.evaluate('audit.snapshot()')
    for length in (1, 2):
        choose(length)
        refs = page.evaluate('audit.setBuilder.rows.map(row => row.track.ref)')
        assert len(refs) == len(set(order())) == 8
        assert all(a != b for a, b in zip(refs, refs[1:])), refs
        assert page.evaluate('audit.snapshot()') == queue
    print('four adjacent pairs separated in 45 and 90 minute drafts')

    load('n=12&dupes&queue&own')
    queue = page.evaluate('audit.snapshot()')
    assert queue['pair'] == ['item-3', 'item-4'] and queue['manual'] == [3,0] and queue['playing']
    choose(1)
    before = order()
    assert len(before) == len(set(before)) == 12
    assert page.evaluate('audit.setBuilder.timed.rows.filter(r=>r.ref==="sc:1").length') == 3
    assert page.evaluate('audit.calls.requests') == 10
    assert page.evaluate('audit.calls.reads') == 1
    pins.nth(3).click()
    pins.nth(8).press('Space')
    assert fixed() == [4,9]
    rebuild.click()
    dialog.locator('.time').wait_for()
    after = order()
    assert [after[3],after[8]] == [before[3], before[8]] == ['item-4','item-9']
    for a,b in [(0,3),(4,8),(9,12)]:
        assert after[a:b] != before[a:b] and set(after[a:b]) == set(before[a:b])
    assert fixed() == [4,9]
    choose(0)
    current = after
    assert page.evaluate('audit.setBuilder.minutes') == 45
    assert page.evaluate('audit.setBuilder.notice') and order() == current and fixed() == [4,9]
    assert shot('shorter') == 12
    pins.nth(8).press('Space')
    choose(0)
    assert page.evaluate('audit.setBuilder.minutes') == 20
    assert fixed() == [4] and order() == current[:7]
    choose(1)
    assert fixed() == [4] and order()[:7] == current[:7]
    assert page.evaluate('audit.calls.reads') == 1
    ends()
    assert page.evaluate('audit.snapshot()') == queue
    assert page.evaluate('audit.calls.plays.length + audit.calls.saved.length') == 0
    assert page.evaluate('audit.calls.writes.filter(([k])=>k.startsWith("audio."))') == []
    saved = order()
    save.click()
    dialog.wait_for(state='detached')
    assert page.evaluate('audit.calls.savedSlots') == [saved]
    assert page.evaluate('audit.snapshot()') == queue
    print('duplicates 12/10, ordered slots on save, three changed gaps, two positions, 45→20 refused until explicit unpin')
    print('queue untouched:', queue)

    for i,(width,height,lang,theme) in enumerate([(1280,720,'ru','classic'), (1280,720,'ru','sonar&mode=light'),
            (1240,790,'uk','classic'),(1340,1240,'es','sonar'),(1920,1080,'pl','classic'),
            (390,760,'de','sonar'),(1280,720,'en','classic'),(920,550,'en','sonar')]):
        page.set_viewport_size({'width':width,'height':height})
        load('lang='+lang+'&theme='+theme)
        if lang == 'de':
            page.evaluate("document.documentElement.style.setProperty('--fs', '1.25')")
        choose(0 if i == 0 else 1)
        pins.nth(1).click()
        pins.nth(3).click()
        assert fixed() == [2,4]
        # При наведении значок и фон должны остаться контрастными в обеих темах.
        if i < 2:
            pins.nth(3).hover()
            backgrounds = dialog.locator('li.pinned .pin').evaluate_all(
                """async pins => {
                  await Promise.all(pins.flatMap(el => el.getAnimations().map(a => a.finished)))
                  return pins.map(el=>getComputedStyle(el).backgroundColor)
                }""")
            assert backgrounds[0] == backgrounds[1], backgrounds
        shot('set' if not i else 'set-light' if i == 1 else lang+'-'+str(width))
        assert dialog.evaluate('el=>el.scrollWidth <= el.clientWidth+1')
        assert all(b.evaluate('el=>el.scrollWidth<=el.clientWidth+1') for b in dialog.locator('button').all())
        if height > 620:
            assert play.evaluate('el => el.getBoundingClientRect().bottom <= window.innerHeight')
        ends()
        pins.first.press('End')
        if i in [0,5,7]:
            shot(lang+'-last')
        page.keyboard.press('Escape')
        dialog.wait_for(state='detached')
        assert page.evaluate('audit.setBuilder.pins.size') == 0
        print('keyboard + bounds',lang,width,height)

    page.set_viewport_size({'width':1280,'height':720})
    load('n=4&none&queue&blocked')
    assert rebuild.count() == 0
    pins.first.click()
    queue = page.evaluate('audit.snapshot()')
    save.click()
    assert fixed() == [1] and page.evaluate('audit.snapshot()') == queue
    page.evaluate('audit.account()')
    dialog.wait_for(state='detached')
    assert page.evaluate('audit.setBuilder.pins.size') == 0
    load('n=4&shuffle')
    pins.first.click()
    assert play.is_disabled() and save.is_enabled()
    assert 'перемешивание' in dialog.inner_text()
    print('blocked copy, no analysis, session change and shuffle respected')

    load('n=12&dupes&own')
    pins.nth(3).click()
    choose_all = order()
    choose(2)
    assert order() == choose_all and fixed() == [4] and page.evaluate('audit.setBuilder.minutes') == 90
    rebuild.click()
    selected = order()
    assert fixed() == [4] and selected[3] == 'item-4'
    if play.is_enabled():
        play.click()
        dialog.wait_for(state='detached')
        assert page.evaluate('audit.calls.playedSlots') == [selected]
        print('ordered slots on explicit play')
    # G05. Изолированные ответы чтения диска. Сам файловый путь проверяет Rust.
    page.set_viewport_size({'width':1280,'height':720})
    load('n=16&queue')
    queue = page.evaluate('audit.snapshot()')
    choose(0)
    original = order()
    assert page.evaluate('audit.setBuilder.timed.nextMs') == 1300000
    check = dialog.locator('.check-files')
    replace = dialog.locator('.replace')
    undo = dialog.locator('.undo-change')
    details = dialog.locator('.availability')
    assert original == ['item-'+str(i+1) for i in range(7)]
    pins.nth(3).click()
    check.click()
    assert 'Сначала открепи' in details.inner_text()
    assert not replace.count()
    pins.nth(3).click()
    replace.wait_for()
    assert page.evaluate('audit.setBuilder.report.ready') == 6
    assert page.evaluate('audit.setBuilder.report.bytes') == 6*550036
    assert page.evaluate('audit.calls.pages') == 2
    assert 'Тихая пристань' in details.inner_text()
    shot('offline-before')
    replace.click()
    undo.wait_for()
    assert page.evaluate('audit.setBuilder.timed.nextMs') == 1300000
    assert order() == original[:3] + ['item-18'] + original[4:]
    assert page.evaluate('audit.setBuilder.report.ready') == 7
    assert page.evaluate('audit.setBuilder.report.analyzed') == 7
    assert page.evaluate('audit.calls.requests') == 16
    assert page.evaluate('audit.snapshot()') == queue
    shot('offline-ready')
    undo.click()
    replace.wait_for()
    assert order() == original and page.evaluate('audit.setBuilder.report.ready') == 6
    assert page.evaluate('audit.setBuilder.timed.nextMs') == 1300000
    assert page.evaluate('audit.snapshot()') == queue
    replace.click()
    undo.wait_for()
    page.evaluate('audit.absent.add("sc:18")')
    play.click()
    assert page.evaluate('audit.calls.plays.length') == 0
    assert page.evaluate('audit.snapshot()') == queue
    assert 'Проверь файлы' in dialog.inner_text()
    print('6/7 → 7/7 → 6/7; exact slots, recheck before play, no extra analysis')
    load('n=16&queue&over')
    choose(0)
    check.click()
    replace.click()
    dialog.locator('.time').wait_for()
    assert order() == original and page.evaluate('audit.setBuilder.swap') is None
    assert 'не помещается' in dialog.inner_text()
    print('long replacement refused without losing original')
    for width,height,lang in [(390,800,'ru'), (320,640,'de'), (1240,720,'uk'), (1340,1240,'es'),
                             (1920,1080,'pl'), (920,550,'en')]:
        page.set_viewport_size({'width':width,'height':height})
        load('n=16&theme=sonar&lang='+lang)
        if lang == 'de':
            page.evaluate("document.documentElement.style.setProperty('--fs','1.25')")
        choose(0)
        check.click()
        replace.wait_for()
        shot('offline-'+lang+'-'+str(width))
        assert dialog.evaluate('el=>el.scrollWidth<=el.clientWidth+1'), (width,lang)
        assert all(b.evaluate('el=>el.scrollWidth<=el.clientWidth+1') for b in dialog.locator('button').all())
        assert dialog.evaluate("""el => {
           const rows=el.querySelector('ol')
           return el.scrollHeight<=el.clientHeight+1 || rows.scrollHeight<=rows.clientHeight+1
        }"""), (width,lang)
        replace.focus()
        replace.press('Enter')
        undo.wait_for()
        assert page.evaluate('audit.setBuilder.report.ready') == 7
        play.focus()
        assert play.evaluate('el=>el.getBoundingClientRect().bottom<=innerHeight+1')
        page.keyboard.press('Escape')
    print('offline editor six languages, recheck and keyboard OK')
    assert not errors, errors
    browser.close()
