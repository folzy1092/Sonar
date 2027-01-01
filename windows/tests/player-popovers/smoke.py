"""Real Svelte controls in Chromium. Run Vite, then this Playwright script."""
import os
from playwright.sync_api import expect, sync_playwright

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5173/tests/player-popovers/smoke.html')

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, locale='ru-RU', reduced_motion='reduce')
    page.goto(URL)
    page.wait_for_function('fixture.settings.loaded')
    for menu in ('blend', 'eq'):
        opener = page.locator('#sound button[aria-haspopup=dialog]').nth(0 if menu == 'blend' else 1)
        panel = page.locator(f'[data-local-menu={menu}]')
        opener.press('Space')
        expect(panel).to_be_visible()
        if menu == 'blend':
            assert panel.get_by_text('Настройки → Аудио', exact=True).count() == 0
            mode = panel.get_by_role('group', name='Переход между треками')
            settings_panel = page.locator('#audio-settings')
            settings_mode = settings_panel.get_by_role('group', name='Переход между треками', include_hidden=True)
            normal = mode.get_by_role('button', name='Обычный', exact=True)
            crossfade = mode.get_by_role('button', name='Кроссфейд', exact=True)
            mix = mode.get_by_role('button', name='Сведение', exact=True)
            expect(normal).to_have_attribute('aria-pressed', 'true')
            crossfade.press('Space')
            expect(crossfade).to_have_attribute('aria-pressed', 'true')
            assert page.evaluate("fixture.settings.get('audio.blend') === false && fixture.settings.get('audio.crossfade') === 6")
            duration = panel.get_by_role('slider', name='Длительность')
            expect(duration).to_be_visible()
            duration.press('End')
            assert page.evaluate("fixture.settings.get('audio.crossfade')") == 12
            mix.press('Enter')
            expect(mix).to_have_attribute('aria-pressed', 'true')
            assert page.evaluate("fixture.settings.get('audio.blend') && fixture.settings.get('audio.crossfade') === 12")
            kinds = panel.get_by_role('group', name='Вид сведения')
            expect(kinds.get_by_role('button')).to_have_count(6)
            selected = kinds.get_by_role('button', name='Фильтр', exact=True)
            selected.press('Space')
            expect(selected).to_have_attribute('aria-pressed', 'true')
            assert page.evaluate("fixture.settings.get('audio.blend_type')") == 'filter'
            # The other surface immediately reflects changes to the common persisted store.
            expect(settings_mode.locator('button[aria-label="Сведение"]')).to_have_attribute('aria-pressed', 'true')
            expect(settings_panel.locator('[aria-label="Фильтр"]')).to_have_attribute('aria-pressed', 'true')
            page.keyboard.press('Escape')
            expect(panel).to_be_hidden()
            expect(opener).to_be_focused()
            opener.click()
            expect(selected).to_have_attribute('aria-pressed', 'true')
            for gate, reason in [('setBlendUnavailable', 'Сведение временно отключено'),
                                 ('setBlendLocked', 'Сведение — только с Sonar Deep.')]:
                page.evaluate(f'fixture.{gate}(true)')
                expect(mix).to_be_disabled()
                expect(panel.get_by_text(reason, exact=False)).to_be_visible()
                expect(normal).to_be_enabled()
                expect(crossfade).to_be_enabled()
                expect(kinds).to_have_count(0)
                assert page.evaluate("fixture.settings.get('audio.blend') && fixture.settings.get('audio.blend_type') === 'filter'")
                page.evaluate(f'fixture.{gate}(false)')
                expect(mix).to_be_enabled()
                expect(selected).to_have_attribute('aria-pressed', 'true')
            normal.press('Space')
            expect(normal).to_have_attribute('aria-pressed', 'true')
            expect(kinds).to_have_count(0)
            assert page.evaluate("fixture.settings.get('audio.blend') === false && fixture.settings.get('audio.crossfade') === 0")
            mix.press('Space')
            expect(selected).to_have_attribute('aria-pressed', 'true')
        else:
            toggle = panel.get_by_role('switch').first
            before = toggle.get_attribute('aria-checked')
            toggle.press('Space')
            expect(toggle).not_to_have_attribute('aria-checked', before)
        assert page.evaluate('fixture.toggles()') == 0
        page.set_viewport_size({'width': 320, 'height': 340})
        for align in ('bottom', 'top'):
            page.locator('#sound').evaluate("(node, align) => node.style.cssText = 'position:fixed; display:flex; left:12px; '+ align +':12px; gap:4px;'", align)
            # Resize should update the panel independently of reopening. After relocating the anchor, scroll invalidates placement.
            page.evaluate("window.dispatchEvent(new Event('scroll'))")
            page.wait_for_function("panel => { const r = document.querySelector(panel)?.getBoundingClientRect(); return r && r.left >= 7 && r.right <= innerWidth-7 && r.top >= 7 && r.bottom <= innerHeight-7 }", arg=f'[data-local-menu={menu}]')
        opener.press('Space')
        expect(panel).to_be_hidden()
        page.set_viewport_size({'width': 1280, 'height': 720})
        page.locator('#sound').evaluate("node => node.style.cssText='position:fixed; display:flex; right:12px; bottom:12px; gap:4px;'")

    # The accepted plan belongs to both specific occurrences. Render actual future plan and invoke real commands.
    page.evaluate('fixture.futurePlan()')
    page.wait_for_function('fixture.player.blend.next !== null')
    opened = page.locator('#sound button[aria-haspopup=dialog]').nth(0)
    opened.click()
    panel = page.locator('[data-local-menu=blend]')
    card = panel.locator('[data-blend-upcoming]')
    expect(card.get_by_text('Стеклянный берег', exact=True)).to_be_visible()
    expect(card.get_by_text('Летний дождь', exact=True)).to_be_visible()
    another = card.get_by_role('button', name='Другой момент')
    preview = card.get_by_role('button', name='К переходу')
    expect(another).to_be_enabled()
    before = page.evaluate('fixture.player.blend.next.plan')
    position = page.evaluate('fixture.player.positionMs')
    another.click()
    selected_plan = page.evaluate('fixture.player.blend.next.plan')
    assert selected_plan != before and page.evaluate('fixture.player.positionMs') == position
    target = page.evaluate('fixture.player.blend.next.bStartAMs - 8000')
    expect(preview).to_be_enabled()
    preview.click()
    assert abs(page.evaluate('fixture.player.positionMs') - target) < .001
    page.evaluate('fixture.replan()')
    page.wait_for_function('fixture.player.blend.next !== null')
    assert page.evaluate('fixture.player.blend.next.plan') == selected_plan
    # Return to a distant future plan so these guards, not the preroll boundary, reject the commands.
    page.evaluate('fixture.media.currentTime=30; fixture.player.positionMs=30000; fixture.player.blend.cancel(); fixture.replan()')
    page.wait_for_function('fixture.player.blend.next !== null')
    expect(another).to_be_enabled()
    # Existing sleep, source extent and finishing-entry gates invalidate a previously shown action synchronously.
    page.evaluate('window.selectedChoice = fixture.player.blend.next; window.selectedScope = fixture.player.blendPlanScope')
    for lock, unlock in [
        ('fixture.sleep.startEndOfTrack()', 'fixture.sleep.cancel()'),
        ('fixture.media.duration = 20', 'fixture.media.duration = 122'),
        ('fixture.player.finishingEntry = 100', 'fixture.player.finishingEntry = null'),
        ('fixture.player.context = "room:fixture"', 'fixture.player.context = null'),
        ('fixture.player.mediaPlayingHook = () => true', 'fixture.player.mediaPlayingHook = null'),
    ]:
        page.evaluate(lock)
        assert page.evaluate('fixture.player.anotherBlendMoment(selectedChoice, selectedScope)') is False
        page.evaluate(unlock)
    # Change an identical ref at the next occurrence: old decision cannot be applied to this new entry.
    page.evaluate('window.oldChoice = fixture.player.blend.next; window.oldScope = fixture.player.blendPlanScope; fixture.replaceOccurrence()')
    expect(another).to_have_count(0)
    assert page.evaluate('fixture.player.anotherBlendMoment(oldChoice, oldScope)') is False
    page.evaluate('fixture.player.durationMs = 15000')
    expect(card.get_by_role('status')).to_have_text('Не удалось подготовить переход')
    page.keyboard.press('Escape')

    # EQ's 12 real sliders and graph are present and readable at narrow / magnified layout.
    page.evaluate('fixture.eqCurve()')
    eq_opener = page.locator('#sound button[aria-haspopup=dialog]').nth(1)
    eq_opener.click()
    eq_panel = page.locator('[data-local-menu=eq]')
    expect(eq_panel.locator('.curve')).to_be_visible()
    expect(eq_panel.get_by_role('slider')).to_have_count(12)
    for width, font in [(1280,16), (320,16), (1280,22), (320,22)]:
        page.set_viewport_size({'width':width, 'height':720})
        page.evaluate('n => fixture.settings.set("appearance.font_size", n)', font)
        page.wait_for_function("""() => {
            const panel=document.querySelector('[data-local-menu=eq]');
            const bands=panel?.querySelector('.bands');
            return !!bands && bands.scrollWidth <= bands.clientWidth + 1 &&
                [...bands.querySelectorAll('.band')].every(e=>e.scrollWidth<=e.clientWidth+1);
        }""")
    page.keyboard.press('Escape')
    page.evaluate('fixture.settings.set("appearance.font_size", 16)')
    page.set_viewport_size({'width':1280,'height':720})

    page.evaluate("""fixture.homeServer.elsewhere = {state: {ref:'sc:42', track:{title:'Track', artist:'Artist'}}, updated_at: Date.now(), device: {platform:'ios'}}""")
    handoff = page.locator('.handoff')
    expect(handoff.get_by_role('button', name='Продолжить с iPhone')).to_be_visible()
    pindiv = page.locator('#pins .pin')
    # Карточка занимает следующую ячейку общей сетки и переносится только после полного ряда.
    grid = page.locator('#pins ul')
    for width, columns in [(1100, 4), (500, 2), (350, 1)]:
        page.set_viewport_size({'width': width, 'height': 720})
        for count in range(7):
            page.evaluate('n => fixture.setPins(n)', count)
            n = min(count, 5)
            expect(pindiv).to_have_count(n)
            page.wait_for_function('[...document.querySelectorAll(".pins li")].every(e => e.getAnimations().every(a => a.playState === "finished"))')
            spot = handoff.bounding_box()
            bounds = grid.bounding_box()
            gap = grid.evaluate('el => parseFloat(getComputedStyle(el).columnGap)')
            assert abs(spot['width'] - 232) <= 1
            assert abs(spot['x'] - bounds['x'] - (n % columns) * (232 + gap)) <= 1
            if not n:
                assert abs(spot['y'] - bounds['y']) <= 1
            else:
                last = pindiv.last.bounding_box()
                if n % columns:
                    assert abs(spot['y'] - last['y']) <= 1
                    assert abs(spot['x'] - last['x'] - last['width'] - gap) <= 1
                else:
                    assert spot['y'] >= last['y'] + last['height'] + gap - 1
    page.evaluate("fixture.homeServer.elsewhere.device.platform = 'android'")
    expect(handoff.get_by_role('button', name='Продолжить с Android')).to_be_visible()
    page.evaluate('fixture.homeServer.elsewhere = null')
    expect(handoff).to_be_hidden()
    browser.close()
    print('PASS: mounted Blend/EQ keyboard and resizing; Home handoff follows pins across rows and window widths')
