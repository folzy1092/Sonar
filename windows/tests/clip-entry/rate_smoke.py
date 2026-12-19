"""FullPlayer rate badge: mounted audio, delayed/failed handoff, fixed-tempo B and native ratechange."""
import io
import base64
import os
import re
import wave
from playwright.sync_api import sync_playwright, expect

audio = io.BytesIO()
with wave.open(audio, 'wb') as wav:
    wav.setparams((1, 2, 8000, 0, 'NONE', 'not compressed'))
    wav.writeframes(bytes(30 * 8000 * 2))

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox', '--disable-dev-shm-usage', '--disable-gpu', '--disable-webgl'])
    page = browser.new_page(viewport={'width': 1280, 'height': 850})
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5139/tests/clip-entry/smoke.html'))
    button = page.locator('button.speed')
    expect(button).to_have_count(1)

    page.evaluate('''(payload) => {
      const bytes = Uint8Array.from(atob(payload), (c) => c.charCodeAt(0))
      window.rate = rateFixture(URL.createObjectURL(new Blob([bytes], {type: 'audio/wav'})))
      void fixture.player.playList(rate.fixtures, 0, null)
    }''', base64.b64encode(audio.getvalue()).decode('ascii'))
    page.wait_for_function('!fixture.player.loading && fixture.player.playing && rate.audio.readyState >= 2')
    page.evaluate('rate.audio.playbackRate = 0.93')
    expect(button).to_have_text('0.93×')
    expect(button).to_have_attribute('title', re.compile(r': x0\.93$'))

    page.evaluate('''() => {
      rate.holdB()
      void fixture.player.playList(rate.fixtures, 1, null)
    }''')
    page.wait_for_function('fixture.player.loading && fixture.player.current?.ref === "sc:44"')
    expect(button).to_have_text('')  # B doesn't have a decoder; never show A's old rate.
    page.evaluate('() => rate.rejectB()')
    page.wait_for_function('!fixture.player.loading && fixture.player.error === "Fixture stream unavailable"')
    expect(button).to_have_text('')  # Failure clears loading, but still must not show A.

    page.evaluate('() => { void fixture.player.playList(rate.fixtures, 0, null) }')
    page.wait_for_function('!fixture.player.loading && fixture.player.playing && rate.audio.readyState >= 2')
    assert page.evaluate('() => rate.fixedTempo()')
    page.evaluate('rate.audio.playbackRate = 0.93')  # Temporary return from blend, not B's target.
    expect(button).to_have_text('0.93×')
    page.evaluate('() => { void fixture.player.next() }')
    page.wait_for_function('fixture.player.loading && fixture.player.current?.ref === "sc:44"')
    expect(button).to_have_text('0.95×')  # 100/105, the new track's fixed-tempo target.
    page.evaluate('() => rate.releaseB()')
    page.wait_for_function('!fixture.player.loading && fixture.player.playing && rate.audio.readyState >= 2')
    assert abs(page.evaluate('rate.audio.playbackRate') - 100 / 105) < 0.0001
    expect(button).to_have_text('0.95×')
    page.evaluate('rate.audio.playbackRate = 0.97')
    expect(button).to_have_text('0.97×')  # Live fixed-tempo B still reports the actual deck.
    assert not errors, errors
    browser.close()
    print('PASS: stale A while loading/failed B, fixed-tempo target and working B decoder rate')
