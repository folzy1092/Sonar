"""E05. Сравнение RMS двух тестовых тонов после настоящих цепочек и автоматизации Web Audio."""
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
  build: { write: false, lib: { entry: 'tests/studio/ambient.ts', name: 'SonarAmbient', formats: ['iife'] } }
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
        assert normal['range'] > 3 and variant['range'] < normal['range']*.3
        assert variant['low'] > normal['low']-1
    browser.close()
