"""Actual FullPlayer speed badge with native Chromium HTMLAudioElement ratechange events; no remote audio needed."""
import os
from playwright.sync_api import sync_playwright, expect

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--no-sandbox'])
    page = browser.new_page(locale='ru-RU')
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(os.getenv('SONAR_FIXTURE', 'http://127.0.0.1:5139/tests/clip-entry/smoke.html'))
    button = page.locator('button.speed')
    expect(button).to_have_count(1)
    page.evaluate('''() => {
      window.a = new Audio(); window.b = new Audio();
      a.playbackRate = 1.05; b.playbackRate = 0.97; fixture.player.audio = a;
    }''')
    expect(button).to_have_text('1.05×')
    page.evaluate('fixture.player.audio = b')
    expect(button).to_have_text('0.97×')
    page.evaluate('a.playbackRate = 1.3; b.playbackRate = 0.93')
    expect(button).to_have_text('0.93×')
    expect(button).to_have_attribute('title', 'Скорость и тональность: x0.93')
    # A user or fixed-tempo target is reported after the transition, not a lingering coefficient.
    page.evaluate('b.playbackRate = 1.205')
    expect(button).to_have_text('1.21×')
    page.evaluate('b.playbackRate = 1')
    expect(button).to_have_text('')
    assert not errors, errors
    browser.close()
    print('PASS: FullPlayer actual active-deck rate at promotion, during return, and at its target')
