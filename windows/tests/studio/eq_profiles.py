"""Y04–06. Настоящие окно EQ и фильтры Web Audio, синтетические выходы и короткий тон вне устройства."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(14000)
    errors, external = [], []
    page.on('pageerror', lambda err: errors.append(str(err)))

    def route(r):
        if r.request.url.startswith((base+'/', 'data:', 'blob:')):
            return r.continue_()
        external.append(urlsplit(r.request.url).hostname)
        return r.abort()

    page.route('**/*', route)
    page.add_init_script("""
      window.routeId=''
      Object.defineProperty(AudioContext.prototype,'sinkId',{ get:()=>routeId })
      AudioContext.prototype.setSinkId=async function(id) {
        if(id==='missing')throw Error('fixture')
        routeId=id
        this.dispatchEvent(new Event('sinkchange'))
      }
      navigator.mediaDevices.enumerateDevices=async()=>['default','test_phones','test_speaker'].map(id=>({
        kind:'audiooutput', deviceId:id, groupId:id
      }))
      navigator.mediaDevices.getUserMedia=async()=>{throw Error('unexpected')}
    """)
    page.goto(base+'/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    run = page.evaluate
    run("""async () => {
        studio.setup()
        const {account}=await import('/src/lib/account.svelte.ts')
        account.checked=true
        const p=fixture.player
        p.entryIds=p.tracks.map((_,i)=>100+i)
        await new Promise(requestAnimationFrame)
        window.eq=listFixture.eq
        window.signal=async()=>{
            const ctx=new OfflineAudioContext(1,24000,48000)
            const osc=ctx.createOscillator()
            osc.frequency.value=64
            const dry=ctx.createGain()
            dry.gain.value=.02
            osc.connect(dry)
            eq.connect(ctx,dry,ctx.destination)
            osc.start()
            const data=(await ctx.startRendering()).getChannelData(0)
            return Math.sqrt(data.slice(12000).reduce((sum,v)=>sum+v*v,0)/12000)
        }
        window.snapshot=()=>[p.volume,p.media?.muted,p.positionMs,p.playing,fixture.music.slice()]
        window.before=snapshot()
        window.writes=[]
        fixture.api.setSetting=async (...args)=>writes.push(args)
        window.output=p.output
        window.linked=()=>JSON.stringify(Object.entries(localStorage).filter(([k])=>k.startsWith('sonar:eq:devices:')))
    }""")
    external.clear()
    panel = page.locator('[data-local-menu=eq]')
    button = lambda name: panel.get_by_role('button', name=name, exact=True)
    page.get_by_role('button', name='Эквалайзер',exact=True).first.click()
    button('Профили звука').click()
    expect(button('Сохранить текущую кривую')).to_be_visible()
    neutral = run('signal()')
    button('Профили звука').click()
    button('Акценты').click()
    button('Басы').click()
    button('Профили звука').click()
    assert run("output.choose('test_phones')")
    button('Сохранить текущую кривую').click()
    assert run("eq.devices.active==='phones' && !linked().includes('test_phones')")
    bass = run('signal()')
    assert bass > 1.3 * neutral, (neutral, bass)
    button('Привязать к этому выходу').click()
    assert run("eq.devices.bound==='phones' && linked().includes('test_phones')")
    page.screenshot(path=out/'phones.png', animations='disabled')
    assert not run("output.choose('missing')")
    assert run("eq.devices.active==='phones'")
    assert run("output.choose('test_speaker')")
    assert run('!eq.devices.active && !eq.devices.bound')
    assert abs(run('signal()') / neutral - 1) < .002
    button('Колонка').click()
    button('Сохранить текущую кривую').click()
    button('Машина').click()
    button('Сохранить текущую кривую').click()
    assert run("eq.devices.active==='car' && !linked().includes('test_speaker')")
    page.keyboard.press('Escape')
    expect(panel).to_have_count(0)
    assert run("output.choose('test_phones')")
    assert run("eq.devices.active==='phones'")
    assert abs(run('signal()') / bass - 1) < .002
    page.get_by_role('button', name='Эквалайзер',exact=True).first.click()
    button('Профили звука').click()
    button('Отвязать от этого выхода').click()
    assert run("!linked().includes('test_phones')")
    assert run("JSON.stringify(before)===JSON.stringify(snapshot()) && writes.length===0")
    assert not external and not errors, (external, errors)
    print('Y04 · Web Audio RMS', neutral, bass, '· profiles, consent, reconnect, no volume, mute, playback or network changes')
    button('Профили звука').click()
    button('Акценты').click()
    button('Басы').click()
    run("eq.setBand(3, 4.7); window.initial=eq.gains.slice()")
    button('Сравнить пресеты').click()
    button('Нейтральный').click()
    balance = panel.get_by_role('slider', name='Баланс A/B')
    expect(balance).to_have_value('100')
    balance.press('Home')
    assert run('eq.gains.every((g,i)=>g===initial[i])')
    balance.press('End')
    assert run('eq.gains.every(g=>g===0)')
    assert abs(run('signal()') / neutral - 1) < .002
    page.keyboard.press('Escape')
    expect(panel).to_have_count(1)
    assert run('eq.gains.every((g,i)=>g===initial[i]) && eq.dirty')
    button('Басы').click()
    button('Сравнить пресеты').click()
    button('Нейтральный').click()
    button('A · Басы').click()
    button('Вокал').click()
    assert run('eq.gains[1]===-2')
    button('Отмена').click()
    assert abs(run('signal()') / bass - 1) < .002
    button('Сравнить пресеты').click()
    button('Нейтральный').click()
    for _ in range(5):
        balance.press('PageDown')
    expect(balance).to_have_value('50')
    half = run('signal()')
    assert neutral < half < bass
    assert run('eq.gains.every((g,i)=>g===eq.devices.gains[i]/2)')
    page.screenshot(path=out/'compare.png', animations='disabled')
    button('Сохранить смесь').click()
    assert run('!eq.dirty && eq.devices.gains[1]===3 && eq.saved[1]===0')
    button('Сравнить пресеты').click()
    button('Басы').click()
    assert run("output.choose('test_speaker')")
    expect(balance).to_have_count(0)
    assert abs(run('signal()') / neutral - 1) < .002
    assert run("JSON.stringify(before)===JSON.stringify(snapshot()) && writes.length===0")
    assert not external and not errors, (external, errors)
    print('Y05 · Web Audio RMS 50%', half, '· exact cancel, save, output change')
    button('Профили звука').click()
    button('Наушники').click()
    button('Включить').click()
    assert abs(run('signal()') / half - 1) < .002
    button('Профили звука').click()
    button('Басы').click()
    button('Профили звука').click()
    button('Использовать до выхода').click()
    expect(panel).to_contain_text('Сейчас · Сессия · Басы')
    run("""async () => {
        const {tempo}=await import('/src/player/tempo.svelte.ts')
        window.tempo=tempo
        window.persisted=[]
        fixture.api.setTrackSound=async (...args)=>persisted.push(args)
        tempo.trackChanged('sc:321', {rate:1, linked:false, pitch:1, space:1, reverb:0, eq:Array(12).fill(0)})
    }""")
    expect(panel).to_contain_text('Сейчас · Для этого трека · Нейтральный')
    expect(panel).to_contain_text('Питч +1 · 1D')
    assert abs(run('signal()') / neutral - 1) < .002
    page.screenshot(path=out/'layers.png', animations='disabled')
    button('Снять EQ трека').click()
    assert abs(run('signal()') / bass - 1) < .002
    assert run('!persisted.length')
    run('tempo.setRate(1.1)')
    page.wait_for_function('persisted.length===1')
    assert run("persisted[0][1].eq.every(g=>g===0) && persisted[0][1].rate===1.1")
    button('Снять EQ сессии').click()
    assert abs(run('signal()') / half - 1) < .002
    button('Использовать EQ трека').click()
    assert abs(run('signal()') / neutral - 1) < .002
    button('Выключить').click()
    assert run('!eq.devices.active && eq.trackActive && tempo.pitch===1 && tempo.rate===1.1')
    run('tempo.trackChanged(null)')
    assert run('!eq.trackMode && !eq.session && !eq.devices.active && eq.gains.every(g=>g===0)')
    assert run("JSON.stringify(before)===JSON.stringify(snapshot()) && writes.length===0")
    assert not external and not errors, (external, errors)
    print('Y06 · track, session, output and fallback on measured signal, recording speed keeps track EQ')
    # Смена языка, размера шрифта и обложки не должна прятать действие за краем окна.
    for width, height, lang, style, font in (
        (1280, 720, 'ru', 'classic', 16), (1340, 1240, 'es', 'sonar', 18),
        (1240, 800, 'de', 'classic', 20), (1920, 1080, 'pl', 'sonar', 16),
        (900, 650, 'uk', 'classic', 18), (840, 660, 'en', 'sonar', 20),
    ):
        page.set_viewport_size({'width':width, 'height':height})
        run("""async ([lang, style, font]) => {
            const {settings, player} = fixture
            const {STYLES} = await import('/src/theme/style.ts')
            settings.mirror('appearance.style', style)
            for (const [key, value] of Object.entries(STYLES.find(s => s.id===style).axes))
                settings.mirror('appearance.' + key, value)
            settings.mirror('general.language', lang)
            settings.mirror('appearance.font_size', font)
            if (lang!=='ru') player.tracks[0].cover_url=player.tracks[style==='sonar'?2:1].cover_url
            await document.fonts.ready
            await new Promise(requestAnimationFrame)
        }""", [lang, style, font])
        expect(panel).to_be_visible()
        if lang != 'ru':
            expect(panel).not_to_contain_text('Профили звука')
            expect(panel).not_to_contain_text('Использовать до выхода')
        if lang == 'de':
            expect(button('Klangprofile')).to_be_visible()
            assert button('Lautsprecher').bounding_box()['height'] <= 40
            expect(button('Bis zum Beenden verwenden')).to_be_visible()
        rect = panel.bounding_box()
        assert rect['x'] >= 0 and rect['y'] >= 0 and rect['x'] + rect['width'] <= width+1, (lang, rect)
        assert rect['y'] + rect['height'] <= height+1, (lang, rect)
        assert panel.evaluate('e=>e.scrollWidth <= e.clientWidth+1'), (lang, rect)
        page.screenshot(path=out/f'layers-{lang}-{style}.png', animations='disabled')
    assert not external and not errors, (external, errors)
    print('Y06 · six languages, two styles, window sizes and font scaling')
    browser.close()
