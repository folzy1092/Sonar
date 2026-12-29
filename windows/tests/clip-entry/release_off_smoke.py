"""Release build policy: no YouTube entry or command, normal playback and local backgrounds still work."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from urllib.parse import urlparse
from playwright.sync_api import sync_playwright, expect

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187/tests/clip-entry/smoke.html')
with TemporaryDirectory() as tmp, sync_playwright() as pw:
    path = Path(tmp) / 'local.webm'
    subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'color=blue:size=96x64:rate=5',
                    '-t', '4', '-c:v', 'libvpx', str(path)], check=True)
    invalid = Path(tmp) / 'invalid.webm'
    invalid.write_bytes(b'Not really a WebM')
    b = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-gpu', '--disable-webgl', '--disable-dev-shm-usage'])
    p = b.new_page(locale='ru-RU', reduced_motion='reduce', viewport={'width': 1366, 'height': 768})
    failures = []
    requests = []
    p.on('pageerror', lambda e: failures.append(str(e)))
    p.on('request', lambda r: requests.append(r.url) if 'youtube' in (urlparse(r.url).hostname or '') or '/clips/search' in r.url else None)
    p.route('https://**', lambda route: route.abort())
    p.add_init_script("Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined})")
    p.goto(URL)
    p.wait_for_function('!!window.fixture')
    p.evaluate("""async () => {
      const {api, remoteFlags, clips, deviceVideo, player} = fixture
      const direct = await api.clipSearch('Fixture', ['Artist']).catch(e => e.message)
      if (direct !== 'clip_search_disabled') throw new Error('Direct API not disabled: ' + direct)
      Object.assign(fixture, {clips, deviceVideo, calls: 0,
        setOff(off, revision) {
          const until = Date.now() + 60_000
          remoteFlags.apply({revision, expires_at: until, off: off ? {clips: until} : {}})
        }})
      api.clipSearch = async () => { fixture.calls++; return {items: []} }
      // Preexisting selected clip + valid current track + visible player still cannot start.
      const ref = player.current.ref
      const ctl = clips.ctl
      fixture.savedClip = JSON.stringify({v: 1, entries: [{ref, selected: ['sFG_1BkjmTw', Date.now() + 60_000], skipped: [], blocked: []}]})
      localStorage.setItem('sonar.clip.watch-links.v1', fixture.savedClip)
      ctl.setTrack({ref, title: 'Fixture', artist: 'Artist', artists: ['Artist']})
      ctl.setVisible(true)
      ctl.toggle()
      ctl.pick('sFG_1BkjmTw')
      if (ctl.searchFor(ref, 'Fixture') || ctl.playManual(ref, 'sFG_1BkjmTw') || clips.handles('play') || clips.handles('toggle')) {
        throw new Error('Clip controller can claim playback')
      }
      // Real audio through the fixture's standard track transport. No network or user media.
      const samples = 80000, wav = new Uint8Array(44 + samples * 2), data = new DataView(wav.buffer)
      const word = (offset, value) => wav.set(new TextEncoder().encode(value), offset)
      word(0, 'RIFF'); data.setUint32(4, wav.length - 8, true); word(8, 'WAVE'); word(12, 'fmt ')
      data.setUint32(16, 16, true); data.setUint16(20, 1, true); data.setUint16(22, 1, true)
      data.setUint32(24, 8000, true); data.setUint32(28, 16000, true)
      data.setUint16(32, 2, true); data.setUint16(34, 16, true); word(36, 'data')
      data.setUint32(40, samples * 2, true)
      rateFixture(URL.createObjectURL(new Blob([wav], {type:'audio/wav'})))
    }""")
    expect(p.get_by_role('button', name='Клипы')).to_have_count(0)
    expect(p.locator('iframe')).to_have_count(0)
    p.set_viewport_size({'width': 1366, 'height': 450})
    p.get_by_role('button', name='Вид и текст', exact=True).click()
    appearance = p.get_by_role('region', name='Вид и текст')
    expect(appearance.locator('button[aria-controls=lyrics-video]')).to_have_count(0)
    expect(appearance.get_by_role('textbox', name='Ссылка на YouTube')).to_have_count(0)
    assert appearance.evaluate("e => getComputedStyle(e).scrollbarWidth") == 'none'
    expect(appearance.get_by_role('button', name='Найти текст заново')).to_be_visible()
    assert appearance.evaluate("e => e.scrollHeight <= e.clientHeight")
    # Only a track with lyrics has enough settings to scroll.
    p.evaluate("""async () => {
      const {lyrics} = fixture
      lyrics.ref = fixture.player.current.ref
      lyrics.status = 'ready'
      lyrics.data = {source:'sonar', isSynced:true, lines:[{text:'Line',time:0,duration:3,isBackground:false}]}
    }""")
    expect(appearance.get_by_role('button', name='Только обложка', exact=True)).to_be_visible()
    expect(appearance.locator('button[aria-controls=lyrics-video]')).to_have_count(0)
    assert appearance.evaluate("e => e.scrollHeight > e.clientHeight")
    appearance.hover()
    p.mouse.wheel(0, 100)
    p.wait_for_function("document.querySelector('.looks .scroll').scrollTop > 0")
    appearance.evaluate("e => e.scrollTop = 0")
    appearance.press('End')
    p.wait_for_function("document.querySelector('.looks .scroll').scrollTop > 0")
    p.keyboard.press('Escape')
    p.set_viewport_size({'width': 1366, 'height': 768})

    more = p.get_by_role('button', name='Меню трека', exact=True)
    more.click()
    menu = p.get_by_role('menu', name='Меню трека')
    assert menu.locator('.scroll').evaluate("e => getComputedStyle(e).scrollbarWidth") == 'none'
    # WINDOWS_UI_REVIEW.md, W4. Проверяем открытое меню до монтирования отдельных компонентов.
    expect(menu.get_by_role('menuitem', name='Следующим', exact=True)).to_be_visible()
    for title in ('Ссылка на YouTube', 'Локальный видеофон'):
        expect(menu.get_by_text(title, exact=True)).to_have_count(0)
    p.keyboard.press('Escape')
    expect(menu).to_have_count(0)
    p.evaluate('fixture.showVideoComponents()')
    controls = p.get_by_role('dialog', name='Проверка компонентов')
    field = controls.get_by_role('textbox', name='Ссылка на YouTube')
    assert 'sFG_1BkjmTw' in field.input_value()  # Existing link is still available.
    external = controls.get_by_role('button', name='Открыть на YouTube')
    field.fill('https://youtube.com.evil.invalid/watch?v=sFG_1BkjmTw')
    expect(external).to_be_disabled()
    field.fill('https://youtu.be/sFG_1BkjmTw?utm_source=fixture')
    external.click()
    assert p.evaluate('fixture.opened') == ['https://www.youtube.com/watch?v=sFG_1BkjmTw']
    expect(controls.get_by_role('button', name='Включить в плеере')).to_have_count(0)
    expect(p.locator('iframe')).to_have_count(0)

    def pick(file):
        with p.expect_file_chooser() as picker:
            controls.get_by_role('button', name='Выбрать видеофайл').click()
        p.evaluate("dispatchEvent(new Event('blur'))")  # Native dialogs can blur the player window.
        picker.value.set_files(file)
    pick(invalid)
    expect(controls.get_by_text('Не удалось открыть видеофайл', exact=True)).to_be_visible()
    pick(path)
    p.wait_for_function("""() => {
      const v = document.querySelector('.local-video.showing video')
      return v?.muted && v.videoWidth === 96 && v.readyState >= 2 && !v.played.length
    }""")
    controls.evaluate('dialog => dialog.close()')
    expect(controls).to_have_count(0)

    p.get_by_role('button', name='Играть', exact=True).click()
    p.wait_for_function("fixture.player.playing && !fixture.player.media.paused && fixture.player.media.currentTime > .1")
    assert p.evaluate("fixture.clips.view.kind === 'off' && !fixture.clips.driving && fixture.calls === 0")
    assert p.evaluate('fixture.opened.length === 1')
    assert p.evaluate("localStorage.getItem('sonar.clip.watch-links.v1') === fixture.savedClip")
    p.get_by_role('button', name='Пауза', exact=True).click()
    p.wait_for_function("!fixture.player.playing && fixture.player.media.paused")

    p.evaluate('fixture.setOff(true, 12)')
    expect(p.locator('.local-video video')).to_have_count(0)
    p.evaluate('fixture.setOff(false, 13)')
    expect(p.locator('.local-video video')).to_have_count(0)
    expect(p.get_by_role('button', name='Клипы')).to_have_count(0)
    assert p.evaluate("fixture.deviceVideo.entry('sc:42').file.name") == 'local.webm'
    assert not failures, failures
    assert not requests, requests
    b.close()
    print('PASS: no video entries, iframe, clip search or playback routing; standalone link and muted background, ordinary audio and remote flag')
