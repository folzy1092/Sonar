"""Открыть автономное сравнение, проверить результат обоих рендеров и навигацию без вывода на динамики."""
from pathlib import Path
import sys, os, json
from playwright.sync_api import sync_playwright

with sync_playwright() as runner:
    browser = runner.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 375, 'height': 812})
    errors, requests = [], []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.on('request', lambda r: requests.append(r.url.split(':')[0]))
    page.goto(Path(sys.argv[1]).resolve().as_uri(), timeout=60000)
    page.wait_for_function('document.body.dataset.ready || false', timeout=120000)
    assert page.locator('body').get_attribute('data-ready') == 'true', page.locator('#status').text_content()
    result = json.loads(page.locator('#probe').text_content())
    assert len(result) == 2
    for width in [320,375,768,1024,1440]:
        page.set_viewport_size({'width': width, 'height':812})
        assert page.evaluate('document.body.scrollWidth <= innerWidth')
    for pair in ['0','1']:
        page.select_option('#pair', pair)
        for i in range(6):
            button = page.locator('[data-version]').nth(i%2)
            button.press('Enter')
            assert page.locator('[aria-pressed=true]').count() == 1
        page.locator('#stop').press('Space')
        assert page.locator('[aria-pressed=true]').count() == 0
    assert not errors, errors
    assert requests == ['file'], requests
    print(result)
    browser.close()
