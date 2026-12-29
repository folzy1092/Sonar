"""Real production canvas components. Run Vite, then this Playwright script.
SONAR_BASELINE=1 records old behavior without applying the regression assertions.
"""
import json
import os
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
baseline = os.environ.get('SONAR_BASELINE') == '1'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=[
        '--disable-gpu', '--disable-dev-shm-usage', '--no-proxy-server'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='no-preference')
    page.route('https://**', lambda route: route.abort())
    page.goto(base + '/tests/visual-performance/smoke.html')
    page.wait_for_function('window.visualPerf')
    def measure(state):
        page.evaluate('s=>visualPerf.state(s)', state)
        page.wait_for_timeout(250)
        before = page.evaluate('visualPerf.counts()')
        page.wait_for_timeout(500)
        after = page.evaluate('visualPerf.counts()')
        result = {k: after[k] - before[k] for k in before}
        print(state, json.dumps(result), flush=True)
        return result

    active = measure('visible')
    assert all(active[k] > 4 for k in active), active
    for reason in ('offscreen', 'inert', 'idle', 'hidden'):
        asleep = measure(reason)
        if not baseline:
            assert all(v == 0 for v in asleep.values()), (reason, asleep)
        resumed = measure('visible')
        assert all(resumed[k] > 4 for k in resumed), (reason, resumed)
    page.evaluate('visualPerf.destroy()')
    before = page.evaluate('visualPerf.counts()')
    page.wait_for_timeout(250)
    assert page.evaluate('visualPerf.counts()') == before, 'leaking animation callbacks after destroy'
    browser.close()
