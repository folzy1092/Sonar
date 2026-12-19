"""Cloud browser test of the actual fullscreen player. Native OS opener is replaced with a recorder."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess
from playwright.sync_api import sync_playwright
with TemporaryDirectory() as tmp, sync_playwright() as pw:
    path = Path(tmp)/'demo.webm'
    subprocess.run(['ffmpeg','-v','error','-f','lavfi','-i','color=blue:size=96x64:rate=5','-t','4','-c:v','libvpx',str(path)],check=True)
    b=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--no-sandbox'])
    p=b.new_page(locale='ru-RU',viewport={'width':1366,'height':768})
    errors=[]; p.on('pageerror',lambda e: errors.append(str(e)))
    p.add_init_script("Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined})")
    p.goto(os.getenv('SONAR_FIXTURE','http://127.0.0.1:5139/tests/clip-entry/smoke.html'))
    p.get_by_role('button',name='Вид и текст',exact=True).click()
    p.locator('button[aria-controls=lyrics-video]').click()
    link=p.get_by_role('button',name='Открыть на YouTube')
    assert link.is_disabled()
    p.get_by_role('textbox',name='YouTube URL').fill('https://youtu.be/abcdefghijk?si=private')
    link.click()
    assert p.evaluate('fixture.opened')==['https://www.youtube.com/watch?v=abcdefghijk']
    with p.expect_file_chooser() as picker: p.get_by_role('button',name='Выбрать видеофайл').click()
    picker.value.set_files(path)
    p.wait_for_function("document.querySelector('.local-video.showing video')?.muted")
    p.keyboard.press('Escape')
    p.evaluate('fixture.player.positionMs=1800')
    p.wait_for_function("Math.abs(document.querySelector('video').currentTime-1.8)<.2")
    p.evaluate('fixture.player.pos=1');p.wait_for_function("!document.querySelector('video')")
    p.get_by_role('button',name='Вид и текст',exact=True).click()
    p.locator('button[aria-controls=lyrics-video]').click()
    assert link.is_disabled()
    assert not p.locator('iframe').count()
    assert not errors, errors
    b.close()
    print('PASS: FullPlayer → Вид и текст → Видео, safe watch action, muted local file, seek, Escape, switch tracks, no stale binding')
