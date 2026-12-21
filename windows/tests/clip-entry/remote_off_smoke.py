"""FullPlayer smoke with real reactive clip teardown and synthetic search/iframe/media."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from playwright.sync_api import sync_playwright, expect

URL = os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5187/tests/clip-entry/smoke.html')
with TemporaryDirectory() as tmp, sync_playwright() as pw:
    path = Path(tmp) / 'local.webm'
    subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'color=blue:size=96x64:rate=5',
                    '-t', '4', '-c:v', 'libvpx', str(path)], check=True)
    b = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-gpu', '--disable-webgl'])
    p = b.new_page(locale='ru-RU', reduced_motion='reduce', viewport={'width': 1366, 'height': 768})
    failures = []
    p.on('pageerror', lambda e: failures.append(str(e)))
    p.route('https://**', lambda route: route.abort())
    p.route('https://www.youtube-nocookie.com/embed/**', lambda route: route.fulfill(content_type='text/html', body='Local iframe'))
    p.add_init_script("Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined})")
    p.goto(URL)
    p.wait_for_function('!!window.fixture')
    p.evaluate("""async () => {
      const {api} = await import('/src/lib/api.ts')
      const {remoteFlags} = await import('/src/lib/remote-flags.svelte.ts')
      const {clips} = await import('/src/lib/clips/session.svelte.ts')
      const {deviceVideo} = await import('/src/lib/local-video/device.svelte.ts')
      const {player} = fixture
      Object.assign(fixture, {clips, deviceVideo, calls: 0, resumes: 0, release: null,
        setOff(off) {
          const until = Date.now() + 60_000
          remoteFlags.apply({revision: 12, expires_at: until, off: off ? {clips: until} : {}})
        },
        play() {
          player.playing = true
          clips.ctl.videoReady('sc:42', 'sFG_1BkjmTw')
          clips.ctl.videoState('sc:42', 'sFG_1BkjmTw', 1)
        }})
      player.pause = () => { player.playing = false }
      player.play = async () => { fixture.resumes++; player.playing = true }
      api.clipSearch = () => new Promise(resolve => {
        fixture.calls++
        fixture.release = () => resolve({items: [{id:'sFG_1BkjmTw', title:'Fixture - sc:42 (Official Video)',
          channel:'Fixture', duration_s:80, category:'10', embeddable:true, syndicated:true}]})
      })
    }""")
    p.get_by_title('Клипы', exact=True).click()
    p.wait_for_function('fixture.calls === 1')
    p.evaluate('fixture.setOff(true)')
    disabled = p.get_by_role('button', name='Клипы: Выключено', exact=True)
    expect(disabled).to_be_disabled()
    p.evaluate('fixture.release()')
    expect(p.locator('iframe')).to_have_count(0)
    assert p.evaluate("fixture.clips.ctl.playManual('sc:42', 'sFG_1BkjmTw')") is False
    assert p.evaluate('fixture.calls === 1 && fixture.opened.length === 0')
    p.get_by_role('button', name='Вид и текст', exact=True).click()
    expect(p.locator('button[aria-controls=lyrics-video]')).to_have_count(0)
    p.keyboard.press('Escape')

    p.evaluate('fixture.setOff(false)')
    expect(p.get_by_title('Клипы', exact=True)).to_be_enabled()
    assert p.evaluate("fixture.clips.view.kind === 'off'")
    p.get_by_role('button', name='Вид и текст', exact=True).click()
    p.locator('button[aria-controls=lyrics-video]').click()
    p.get_by_role('textbox', name='Ссылка на YouTube').fill('youtube.com/watch?v=sFG_1BkjmTw')
    p.get_by_role('button', name='Включить в плеере', exact=True).click()
    expect(p.locator('iframe')).to_have_count(1)
    p.evaluate('fixture.play()')
    assert p.evaluate('fixture.clips.driving && !fixture.player.playing')
    p.evaluate('fixture.setOff(true)')
    expect(p.locator('iframe')).to_have_count(0)
    p.wait_for_function("fixture.clips.view.kind === 'off' && fixture.resumes === 1 && fixture.player.playing")

    p.evaluate('fixture.setOff(false)')
    p.get_by_role('button', name='Вид и текст', exact=True).click()
    p.locator('button[aria-controls=lyrics-video]').click()
    with p.expect_file_chooser() as picker:
        p.get_by_role('button', name='Выбрать видеофайл').click(force=True)
    picker.value.set_files(path)
    p.wait_for_function("document.querySelector('.local-video.showing video')?.muted")
    p.evaluate('fixture.setOff(true)')
    expect(p.locator('.local-video video')).to_have_count(0)
    assert p.evaluate("fixture.deviceVideo.entry('sc:42').file.name") == 'local.webm'
    p.evaluate('fixture.setOff(false)')
    expect(p.locator('.local-video video')).to_have_count(0)
    assert p.evaluate('fixture.resumes === 1 && fixture.player.playing && !fixture.deviceVideo.enabled')
    assert not failures, failures
    b.close()
    print('PASS: stale search, blocked manual/link and controls, current iframe exits with one audio resume, local file retained without autoplay')
