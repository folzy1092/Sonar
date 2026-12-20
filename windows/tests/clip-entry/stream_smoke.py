"""Mount FullPlayer with real audio and a deterministic cross-origin iframe; never contact YouTube."""
import base64
import io
import os
import wave
from playwright.sync_api import sync_playwright, expect

audio = io.BytesIO()
with wave.open(audio, 'wb') as wav:
    wav.setparams((1, 2, 8000, 0, 'NONE', 'not compressed'))
    wav.writeframes(bytes(30 * 8000 * 2))

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-gpu', '--disable-webgl'])
    page = browser.new_page(locale='ru-RU', viewport={'width': 1322, 'height': 761})
    errors, loads = [], []
    page.on('pageerror', lambda e: errors.append(str(e)))
    def serve_player(route):
        loads.append(route.request.url)
        return route.fulfill(content_type='text/html', body="""<button id="native">Play video</button><script>
          const send = (o) => parent.postMessage(JSON.stringify(o), '*')
          let knocks = 0; window.commands = [];
          window.addEventListener('message', e => {
            const m = JSON.parse(e.data)
            if (m.event === 'listening') {
              // An incidental message is not a handshake. Only the second knock makes the player ready.
              if (++knocks === 1) send({event:'initialDelivery',info:{duration:30}})
              if (knocks === 2) send({event:'onReady'})
            }
            if (m.func) window.commands.push(m.func)
            if (m.func === 'playVideo' && !location.pathname.includes('timeout0001')) send(location.pathname.includes('abcdefghijk') ?
              {event:'onStateChange',info:1} : {event:'onAutoplayBlocked'})
            if (m.func === 'pauseVideo') send({event:'onStateChange',info:2})
          })
          native.onclick = () => send({event:'onStateChange',info:1})
        </script>""")
    page.route('https://www.youtube-nocookie.com/embed/**', serve_player)
    page.route('https://i.ytimg.com/**', lambda route: route.abort())
    page.goto(os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5139/tests/clip-entry/smoke.html'))
    page.wait_for_function('!!window.rateFixture')
    page.evaluate('''async (encoded) => {
        const bytes = Uint8Array.from(atob(encoded), c => c.charCodeAt(0))
        window.rate = rateFixture(URL.createObjectURL(new Blob([bytes], {type:'audio/wav'})))
        const {api} = await import('/src/lib/api.ts')
        api.clipSearch = async label => ({items:[{id:label==='sc:42'?'abcdefghijk':'lmnopqrstuv', title:'Fixture - '+label+' (Official Video)',channel:'FixtureVEVO', duration_s:80,category:'10',embeddable:true,syndicated:true}]})
        await fixture.player.playList(rate.fixtures,0,null)
        const {clips} = await import('/src/lib/clips/session.svelte.ts')
        window.clips = clips
    }''', base64.b64encode(audio.getvalue()).decode('ascii'))
    page.wait_for_function('fixture.player.playing && !rate.audio.paused')
    page.locator('button[title="Клипы"]').click()
    iframe = page.frame_locator('iframe')
    expect(iframe.locator('#native')).to_be_visible(timeout=5000)
    page.wait_for_function('clips.video.ready', timeout=5000)
    page.evaluate("""window.soundButtons = [...document.querySelectorAll('.sound-wrap button')]
      if (!soundButtons.length) throw Error('missing sound controls')""")
    start = page.evaluate('rate.audio.currentTime')
    page.wait_for_timeout(650)
    assert page.evaluate('fixture.player.playing && !rate.audio.paused && !clips.driving'), "iframe ready stopped Sonar"
    assert page.evaluate('rate.audio.currentTime') > start + .4, 'audio clock froze'
    assert len(loads) == 1, loads
    frame = iframe.locator('#native')
    frame.evaluate("() => parent.postMessage(JSON.stringify({event:'onStateChange',info:3}), '*')")
    expect(page.get_by_text('Буферизация видео…', exact=True)).to_be_visible()
    frame.evaluate("() => parent.postMessage(JSON.stringify({event:'infoDelivery',info:{videoLoadedFraction:0.41}}), '*')")
    expect(page.get_by_text('Буфер видео: 41%', exact=True)).to_be_visible()
    assert page.evaluate('fixture.player.playing && !rate.audio.paused'), 'buffering stole music'
    transport=page.locator('button.play')
    expect(transport).to_have_accessible_name('Пауза')
    transport.click(); page.wait_for_function('rate.audio.paused && !clips.driving')
    expect(transport).to_have_accessible_name('Играть')
    transport.click(); page.wait_for_function('!rate.audio.paused && !clips.driving')
    page.get_by_role('button',name='Смотреть вместо воспроизведения').click()

    page.wait_for_function('clips.driving && rate.audio.paused')
    # Exercise actual FullPlayer layout, not just its numbers. Keep the official frame untouched.
    page.evaluate('''async () => {
      await import('/src/app.css')
      const {settings} = await import('/src/lib/settings.svelte.ts')
      settings.set('player.visualizer_full', true)
    }''')
    page.mouse.move(20,120); page.wait_for_timeout(250)
    heart = page.locator('button.heart')
    expect(heart).to_have_attribute('aria-pressed','false')
    heart.hover(); page.wait_for_timeout(180)
    assert .35 < heart.locator('.heart-fill').evaluate('e=>Number(getComputedStyle(e).opacity)') < .75
    page.mouse.move(20,120); page.wait_for_timeout(200)
    assert heart.locator('.heart-fill').evaluate('e=>Number(getComputedStyle(e).opacity)') == 0
    # The latest idle requirement preserves the frame/credits/timeline geometry. Native iframe fullscreen remains independent.
    frame_box, credits_box, timeline = page.locator('.frame'), page.locator('.who'), page.locator('.timeline')
    before = [box.bounding_box() for box in (frame_box, credits_box, timeline)]
    page.wait_for_selector('.fs.away', timeout=4500)
    page.wait_for_function("getComputedStyle(document.querySelector('.timeline')).opacity === '0'")
    assert [box.bounding_box() for box in (frame_box, credits_box, timeline)] == before
    assert timeline.evaluate("e=>e.inert && getComputedStyle(e).pointerEvents==='none'")
    assert page.locator('.viz').evaluate('e=>getComputedStyle(e).opacity') == '1'
    page.mouse.move(35,120)
    page.wait_for_function("getComputedStyle(document.querySelector('.timeline')).opacity === '1'")
    assert [box.bounding_box() for box in (frame_box, credits_box, timeline)] == before
    assert page.locator('iframe').evaluate('e=>e.allowFullscreen')
    assert len(loads)==1
    # Equivalent CSS viewport of 1280×720 at 125%, including the physical pixel scale.
    cdp = page.context.new_cdp_session(page)
    cdp.send('Emulation.setDeviceMetricsOverride', {'width':1024,'height':576,'deviceScaleFactor':1.25,'mobile':False})
    page.wait_for_timeout(250)
    small=page.locator('.frame').bounding_box()
    assert abs(small['width']/small['height']-16/9)<.02 and small['width']<=1024
    assert page.evaluate('devicePixelRatio === 1.25 && innerWidth === 1024')
    assert page.locator('.fs').evaluate('e=>e.scrollWidth<=e.clientWidth+1')
    cdp.send('Emulation.clearDeviceMetricsOverride')
    # The lyric strip follows video time, not the held Sonar audio. Browsing does not seek either source.
    page.set_viewport_size({'width': 1920, 'height': 1080})
    page.evaluate('''async () => {
      await import('/src/app.css');
      const {hotkeys} = await import('/src/lib/hotkeys.svelte.ts');
      window.addEventListener('keydown', (event) => hotkeys.handleSpace(event), true);
      window.addEventListener('keydown', (event) => hotkeys.handleKey(event));
      window.addEventListener('keyup', (event) => hotkeys.handleKeyUp(event));
      const {lyrics} = await import('/src/lyrics/lyrics.svelte.ts');
      lyrics.ref = 'sc:42'; lyrics.offset = 0; lyrics.status = 'ready'; lyrics.view = 'both';
      lyrics.data = {source:'sonar',isSynced:true,lines: ['Previous', 'Current', 'Next', 'Last']
        .map((text,index) => ({text,time:index*15,duration:15,isBackground:false}))};
    }''')
    frame.evaluate("() => parent.postMessage(JSON.stringify({event:'infoDelivery',info:{currentTime:16,duration:80}}), '*')")
    strip = page.locator('.clip-lines')
    # Current Sonar words default to visible. An explicit cover-only choice still hides them.
    expect(strip).to_be_visible()
    page.get_by_role('button',name='Вид и текст',exact=True).click()
    expect(page.get_by_role('button',name='Обложка и текст',exact=True)).to_have_attribute('aria-pressed','true')
    page.get_by_role('button',name='Только обложка',exact=True).click()
    expect(strip).to_have_count(0)
    page.get_by_role('button',name='Обложка и текст',exact=True).click()
    page.keyboard.press('Escape')

    expect(strip.locator('.prev')).to_have_text('Previous')
    expect(strip.locator('.cur')).to_have_text('Current')
    expect(strip.locator('.next')).to_have_text('Next')
    page.evaluate("""() => {
        const node=document.querySelector('.clip-lines .line-set')
        const animate=node.animate.bind(node);window.lineMotions=[]
        node.animate=(frames,options)=>{lineMotions.push([frames.length,options.duration]);return animate(frames,options)}
    }""")
    page.wait_for_timeout(180)
    frame.evaluate("() => parent.postMessage(JSON.stringify({event:'infoDelivery',info:{currentTime:31,duration:80}}),'*')")
    expect(strip.locator('.cur')).to_have_text('Next')
    assert page.evaluate('lineMotions.length===1 && lineMotions[0][1]<=180')
    frame.evaluate("() => parent.postMessage(JSON.stringify({event:'infoDelivery',info:{currentTime:16,duration:80}}),'*')")
    expect(strip.locator('.cur')).to_have_text('Current')
    seeks = frame.evaluate("() => commands.filter(command => command === 'seekTo').length")
    region = strip.get_by_role('region', name='Текст песни')
    region.press('Space')
    page.wait_for_function('!clips.videoWant')
    region.press('Space')
    page.wait_for_function('clips.videoWant')
    region.press('ArrowDown')
    expect(strip.locator('.cur')).to_have_text('Next')
    region.press('ArrowUp')
    expect(strip.locator('.cur')).to_have_text('Current')
    strip.hover()
    page.mouse.wheel(0, 100)
    expect(strip.locator('.cur')).to_have_text('Next')
    expect(strip.locator('.next')).to_have_text('Last')
    strip.get_by_role('button', name='Продолжить').press('Space')
    expect(strip.locator('.cur')).to_have_text('Current')
    expect(strip.get_by_role('button', name='Продолжить')).to_be_hidden()
    assert frame.evaluate("() => commands.filter(command => command === 'seekTo').length") == seeks
    assert page.evaluate('clips.driving && rate.audio.paused')
    assert page.evaluate('clips.ctl.playManual("sc:42","abcdefghijk") && clips.driving')
    page.wait_for_timeout(600)
    assert page.evaluate('clips.driving && rate.audio.paused && !!document.querySelector("iframe")'), 'lost active iframe'
    assert len(loads) == 1, loads
    assert page.evaluate("soundButtons.every((btn, i) => btn === document.querySelectorAll('.sound-wrap button')[i])"), 'sound controls remounted'
    page.evaluate('''() => {
        let endedCalls = 0;
        const next = fixture.player.next, cut = fixture.player.cutShortAtEnd;
        fixture.player.next = () => { endedCalls++; };
        fixture.player.cutShortAtEnd = () => { endedCalls++; return false; };
        Object.defineProperty(rate.audio, 'ended', {configurable:true, value:true});
        try { rate.audio.dispatchEvent(new Event('ended')); }
        finally { delete rate.audio.ended; fixture.player.next = next; fixture.player.cutShortAtEnd = cut; }
        if (endedCalls) throw Error('queued audio ended advanced the clip');
    }''')
    page.get_by_title('Вернуться к треку', exact=True).click()
    page.wait_for_function('fixture.player.playing && !rate.audio.paused && !clips.driving && !document.querySelector("iframe")')
    page.evaluate('fixture.player.next()')
    page.wait_for_function('clips.video.key === "sc:44|lmnopqrstuv" && clips.video.ready', timeout=5000)
    assert page.evaluate('fixture.player.playing && !rate.audio.paused && !clips.driving')
    assert len(loads) == 2, loads
    # Retry even in the same rendering tick as failure: an identical URL must get a fresh handshake.
    page.evaluate('''() => {
        clips.ctl.videoError('sc:44','lmnopqrstuv','timeout');
        if (!clips.ctl.playManual('sc:44','lmnopqrstuv')) throw Error('retry failed');
    }''')
    page.wait_for_function('clips.video.ready && clips.ctl.view.phase === "blocked"', timeout=5000)
    assert len(loads) == 3, loads
    assert page.evaluate('fixture.player.playing && !rate.audio.paused && !clips.driving')
    # After the policy rejects play, a click IN the real frame surface takes ownership
    # without any extra Sonar button. No call to the controller substitutes for this click.
    expect(page.locator('button.play')).to_have_accessible_name('Пауза')
    page.locator('button.play').click()
    page.wait_for_function('rate.audio.paused && !clips.driving && clips.view.phase === "blocked"')
    page.locator('button.play').click()
    page.wait_for_function('!rate.audio.paused && !clips.driving')
    iframe.locator('#native').click()
    page.wait_for_function('clips.driving && rate.audio.paused')
    page.get_by_title('Вернуться к треку',exact=True).click()
    page.wait_for_function('fixture.player.playing && !rate.audio.paused && !clips.driving')
    page.evaluate("clips.ctl.playManual('sc:44','lmnopqrstuv')")
    page.wait_for_function('clips.video.ready && clips.ctl.view.phase === "blocked"')
    # Simulate rapid consecutive player messages in one task: actual media.paused changes
    # immediately, even while the Sonar store is still waiting for its queued pause event.
    page.evaluate('''() => {
        clips.ctl.videoState('sc:44','lmnopqrstuv',1);
        if (!rate.audio.paused || !fixture.player.playing) throw Error('fixture missed native pause race');
        clips.ctl.videoError('sc:44','lmnopqrstuv',5);
    }''')
    page.wait_for_function('fixture.player.playing && !rate.audio.paused && !clips.driving', timeout=5000)
    # A timeout isn't a provider denial: abandon that attempt. Even a late PLAYING
    # bearing the true origin and the old WindowProxy cannot take ownership.
    page.evaluate("clips.ctl.playManual('sc:44','timeout0001')")
    page.wait_for_function('clips.view.phase === "starting"')
    page.evaluate("window.oldFrame = document.querySelector('iframe').contentWindow")
    page.wait_for_function('clips.view.phase === "blocked" && oldFrame !== document.querySelector("iframe").contentWindow',timeout=8000)
    page.evaluate("""window.dispatchEvent(new MessageEvent('message',{
        source:oldFrame,origin:'https://www.youtube-nocookie.com',
        data:JSON.stringify({event:'onStateChange',info:1})}))""")
    assert page.evaluate('!clips.driving && !rate.audio.paused')
    assert iframe.locator('#native').evaluate("() => !commands.includes('playVideo')")
    iframe.locator('#native').click()
    page.wait_for_function('clips.driving && rate.audio.paused')
    assert not errors, errors
    browser.close()
    print('PASS: automatically found clip; music advances through preload and ready; explicit video activation pauses audio; one stable iframe per track; return restores music and next clip is found automatically')
