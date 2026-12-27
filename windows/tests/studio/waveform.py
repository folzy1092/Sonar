"""I04. Локальная подмена только байтов файла. Декодер, свёртка и полоса плеера настоящие."""
import io
import math
import os
import struct
import sys
import wave
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
assert urlsplit(base).hostname == '127.0.0.1'
memory = io.BytesIO()
with wave.open(memory, 'wb') as target:
    target.setparams((2, 2, 44100, 0, 'NONE', ''))
    frames = bytearray()
    for frame in range(4 * 44100):
        s = round(26214 * math.sin(2 * math.pi * frame / 100))
        frames += struct.pack('<hh', *[(0, 0), (0, s), (s, -s), (s // 4, 0)][frame // 44100])
    target.writeframes(frames)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    failures, reads = [], []
    page.on('pageerror', lambda exc: failures.append(str(exc)))
    def serve(route):
        url = route.request.url
        if url.startswith(base + '/file?'):
            reads.append(url)
            data = memory.getvalue() if len(reads) == 1 else b'bad'
            return route.fulfill(content_type='audio/wav', body=data, headers={'Content-Length': str(len(data))})
        return route.continue_() if url.startswith((base+'/', 'data:', 'blob:')) else route.abort()
    page.route('**/*', serve)
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=90000)
    page.evaluate("""() => {
        studio.setup()
        const {settings,api,player} = fixture
        settings.set('player.slider', 'normal')
        settings.set('appearance.progress_look','line')
        settings.set('player.waveform',false)
        api.blendSource = async ref => ({url: location.origin+'/file?ref='+encodeURIComponent(ref), temp:false})
        player.tracks = [{...player.current,ref:'local:peaks',duration_ms:4000}]
        player.order = [0]
        player.positionMs = 1600
        player.clock.hold(1.6)
        player.durationMs = 4000
    }""")
    page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
    track = page.locator('.fs .seek .track').first
    track.wait_for()
    page.evaluate("document.fonts.ready")
    page.wait_for_timeout(450)
    page.mouse.move(10,10)
    page.screenshot(path=out/'before.png')
    assert not reads
    page.evaluate("fixture.settings.set('player.waveform', true)")
    bars = track.locator('.bars:not(.past) i')
    bars.first.wait_for(timeout=12000)
    for width, height in [(1280,720), (1920,1080), (800,640)]:
        page.set_viewport_size({'width':width,'height':height})
        page.wait_for_timeout(400)
        assert track.locator('input').evaluate("e => getComputedStyle(e).backgroundImage") == "none"
        assert track.evaluate("e => Math.abs(parseFloat(e.style.getPropertyValue('--fill'))-40)<1")
        levels = bars.evaluate_all("els => els.map(e=>parseFloat(e.style.height))")
        assert len(levels) > 16
        for part,expected in enumerate([5,80,80,20]):
            section = levels[int(len(levels)*(part+.12)/4):int(len(levels)*(part+.88)/4)]
            assert section and all(abs(x-expected)<.2 for x in section), (part, section)
        print(width, len(levels), 'тишина, правый, противофаза, тихий левый OK')
        page.screenshot(path=out/f'after-{width}.png')
    page.evaluate("fixture.settings.set('player.waveform',false)")
    expect(bars).to_have_count(0)
    page.evaluate("fixture.settings.set('player.waveform',true)")
    bars.first.wait_for()
    assert len(reads) == 1
    page.evaluate("fixture.player.tracks = [{...fixture.player.current,ref:'local:broken'}]")
    expect(bars).to_have_count(0)
    page.wait_for_timeout(400)
    assert len(reads) == 2 and not failures, (reads, failures)
    expect(bars).to_have_count(0)
    browser.close()
