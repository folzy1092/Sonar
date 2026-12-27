"""E06. Вход в полосу, участок голоса и возврат к исходному сигналу."""
import os
import subprocess
from pathlib import Path
from playwright.sync_api import sync_playwright

# Встроенная тестовая страница без внешней сети и смены контекста при обновлении Vite.
root = Path(__file__).resolve().parents[2]
code = subprocess.check_output(['node', '--input-type=module', '-e', """
import { build } from 'vite'
const built = await build({
  configFile: false, logLevel: 'silent',
  build: { write: false, lib: { entry: 'tests/studio/hat-voice.ts', name: 'SonarAmbient', formats: ['iife'] } }
})
const files = (Array.isArray(built) ? built[0] : built).output
process.stdout.write(files.find(f => f.type === 'chunk').code)
"""], cwd=root, text=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page()
    page.route('**/*', lambda r: r.abort())
    page.add_script_tag(content=code)
    for rate in (44100, 48000):
        values = page.evaluate('rate => SonarAmbient.measure(rate)', rate)
        print(rate,values)
        normal, variant = values
        for old, current in zip(normal, variant):
            assert abs(old[0]-current[0]) < .02
            assert abs(old[2]-current[2]) < .02
            assert abs(current[2]+16.99) < .1
            assert current[3] < .205
        assert abs(variant[0][1]-normal[0][1]) < .1
        assert -4.7 < variant[1][1]-normal[1][1] < -4
    browser.close()
