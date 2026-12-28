"""D03. Перекрытие импульсов двух каналов в окнах 25 мс, порог RMS 0,02."""
import json
import os
import sys
from pathlib import Path
import subprocess
from playwright.sync_api import sync_playwright

out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width": 1280, "height": 720}, reduced_motion="reduce", has_touch=True)
    page.set_default_timeout(25000)
    page.set_default_navigation_timeout(30000)
    errors = []
    page.on("pageerror", lambda e: (errors.append(str(e)), print("pageerror", e)))
    target = (out/'compare.html').resolve()
    subprocess.run(['node',str(Path(__file__).with_name('build.mjs')),str(target)],check=True)
    page.route('**/*', lambda r: r.fulfill(path=target) if r.request.url == 'https://sonar.test/drums' else r.abort())
    page.goto('https://sonar.test/drums')
    page.locator('body[data-ready]').wait_for(timeout=60000)
    assert page.locator('body').get_attribute('data-ready') == 'true', page.locator('#status').text_content()
    rows = json.loads(page.locator('#probe').text_content())
    print(rows)
    (out/'levels.json').write_text(json.dumps(rows,indent=2))
    baseline, smooth, echo, choice = rows
    assert baseline['bars'] == 4 and choice['kind'] == 'filter'
    assert choice['overlapMs'] < baseline['overlapMs'] and choice['common'] < smooth['common']
    assert choice['overlapMs'] == 0 and choice['first'] == 0
    assert 0 <= choice['first'] < echo['first']
    assert not errors,errors
    browser.close()
