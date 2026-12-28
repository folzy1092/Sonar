"""Owner build 615: both production queue surfaces, same synthetic track in all three sections."""
from pathlib import Path
from urllib.parse import urlsplit
import os, sys
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5349').rstrip('/')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
    for side in [True, False]:
        page = browser.new_page(viewport={'width': 1367, 'height': 820}, reduced_motion='no-preference')
        page.on('console', lambda m: print(m.text) if m.type == 'error' and '500' in m.text else None)
        errors = []
        page.on('pageerror', lambda e: (errors.append(str(e)),print('PAGE ERROR:', e)))
        page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
        page.goto(base+('/tests/queue/preview.html' if side else '/tests/studio/screens.html'), wait_until='commit')
        page.wait_for_function('!!window.fixture && '+('true' if side else '!!window.studio && !!fixture.settings.loaded'),timeout=120000)
        if not side:
            page.evaluate("""() => {
                studio.setup(); const p=fixture.player
                fixture.settings.set('queue.show',true); fixture.settings.set('queue.position','bottom')
                fixture.settings.set('appearance.animations',true)
                const original=p.tracks
                p.tracks=[0,1,0,2,0,3].map(i=>original[i]); p.order=[0,1,2,3,4,5]
                p.entryIds=p.order.map(i=>101+i); p.pos=2;p.context='favorites';p.autoIndices=new Set()
                fixture.loads=[];fixture.toggles=[]; p.load=async()=>fixture.loads.push(p.entryIds[p.order[p.pos]])
                p.command=async(c)=>fixture.toggles.push(c); p.saveState=()=>{}
                studio.router.go('player')
            }""")
        area = page.locator('.pane [data-queue-scroll]' if side else 'section.panel.queue')
        b = lambda name: area.get_by_role('button',name=name,exact=True)
        row = lambda ident: area.locator(f'[data-queue-entry="{ident}"] [data-track-row]')
        state = lambda: page.evaluate('[fixture.player.order.map(i=>fixture.player.entryIds[i]), fixture.player.pos, fixture.loads, fixture.toggles]')
        expect(row(101)).to_be_visible()
        assert row(101).evaluate("""el => {
            const parent = el.parentElement.getBoundingClientRect()
            const box = el.getBoundingClientRect()
            return Math.abs(parent.right - box.right) <= 1 && el.scrollWidth <= el.clientWidth + 1
        }"""), "queue track should fill the row without horizontal overflow"
        first = state()
        choose=b('Выбрать треки')
        expect(choose).to_be_visible(timeout=20000)
        choose.click(trial=True)
        choose.focus()
        relative_y = lambda: area.evaluate("(el)=>el.querySelector('.rows').getBoundingClientRect().top-el.getBoundingClientRect().top+el.scrollTop")
        initial=relative_y()
        choose.press('Enter')
        expect(b('Выйти из выбора')).to_be_focused()
        assert abs(initial-relative_y())<1, (initial,relative_y())
        assert area.locator('.row.queue.selecting').count()==6
        row(101).click()
        row(103).press('Space')
        row(105).press('Enter')
        pressed=lambda: area.locator('[aria-pressed=true][data-track-row]').evaluate_all('rows=>rows.map(r=>Number(r.parentElement.dataset.queueEntry))')
        assert pressed()==[101,103,105] and state()==first, (pressed(),state(),first)
        expect(b('Убрать из очереди')).to_be_disabled()
        expect(b('Следующими')).to_be_disabled()
        expect(b('Сохранить выбранные как плейлист')).to_be_enabled()
        expect(b('Переместить выделенные треки')).to_have_count(0)
        page.emulate_media(reduced_motion='reduce')
        assert area.locator('.mode.editing').evaluate("e => getComputedStyle(e).transform") in ['none','matrix(1, 0, 0, 1, 0, 0)']
        area.locator('.queue-tools').screenshot(path=out/('after-pane-bar.png' if side else 'after-player-bar.png'),animations='disabled')
        if side: page.locator('.pane').screenshot(path=out/'after-pane.png',animations='disabled')
        else:
            area.locator('.queue-tools').scroll_into_view_if_needed()
            page.screenshot(path=out/'after-player.png',animations='disabled')
        row(105).press('Control+a'); row(105).press('Control+a')
        assert pressed()==[101,102,103,104,105,106] and state()==first
        b('Снять выбор').click(); row(101).click(); row(104).press('Shift+Enter')
        assert pressed()==[101,102,103,104] and state()==first
        row(104).press('Escape')
        expect(choose).to_be_focused()
        assert state()==first and abs(initial-relative_y())<1
        choose.click(); row(106).press('Enter')
        expect(b('Убрать из очереди')).to_be_enabled()
        expect(b('Переместить выделенные треки')).to_have_count(1)
        page.evaluate('fixture.player.pos=5')
        expect(row(106)).to_have_attribute('aria-pressed','true')
        expect(b('Убрать из очереди')).to_be_disabled()
        expect(b('Очистить очередь')).to_be_disabled()
        b('Выйти из выбора').press('Enter')
        choose.click()
        expect(row(106)).to_have_attribute('aria-pressed','false')
        # Last track: selection still exists, but nothing can accidentally skip, delete or move it.
        if side:
            page.evaluate("""() => {
                const p=fixture.player, sample=p.tracks[0]
                p.tracks=Array.from({length:80}, (_,i)=>({...sample,title:'Синтетика '+i}))
                p.order=p.tracks.map((_,i)=>i);p.entryIds=p.order.map(i=>201+i);p.pos=8;p.blend.phase='prerolling'
            }""")
            b('Выбрать все').click()
            expect(area.locator('.count')).to_have_text('Выбрано: 77 треков')  # 5 previous + current + 71 next, including outside DOM.
            assert area.locator('.selected[data-track-row]').count()<77
            b('Снять выбор').click(); row(210).press('Enter')  # incoming, already accepted by Blend
            expect(b('Убрать из очереди')).to_be_disabled()
            expect(b('Сохранить выбранные как плейлист')).to_be_enabled()
            b('Очистить очередь').click()
            expect(row(210)).to_have_attribute('aria-pressed','false')
            page.evaluate("fixture.player.pos=9")
            b('Очистить очередь?').click()  # confirmation for the old tail cannot remove the changed one
            assert len(state()[0])==80
            b('Очистить очередь?').click()
            assert state()[0]==list(range(201,212))  # includes active and new preroll entry
        assert not errors, errors
        print(('SidePane' if side else 'Player')+': history/current/next, same refs, keys, range, select all, focus, layout stability, live advance OK')
        page.close()
    browser.close()
