"""Cloud browser test of the actual fullscreen player. Native OS opener is replaced with a recorder."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess
from playwright.sync_api import sync_playwright
with TemporaryDirectory() as tmp, sync_playwright() as pw:
    path = Path(tmp)/'demo.webm'
    subprocess.run(['ffmpeg','-v','error','-f','lavfi','-i','color=blue:size=96x64:rate=5','-t','4','-c:v','libvpx',str(path)],check=True)
    b=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--disable-webgl'])
    p=b.new_page(locale='ru-RU',viewport={'width':1366,'height':768})
    errors=[]; p.on('pageerror',lambda e: errors.append(str(e)))
    p.route('https://**', lambda route: route.abort())
    p.add_init_script("Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined})")
    p.goto(os.getenv('SONAR_FIXTURE','http://127.0.0.1:5139/tests/clip-entry/smoke.html'))
    p.get_by_role('button',name='Клипы',exact=True).click()
    p.get_by_role('button',name='Прямая ссылка',exact=True).click()
    launch=p.get_by_role('button',name='Включить в плеере',exact=True)
    assert launch.is_disabled()
    p.get_by_role('textbox',name='Ссылка на YouTube').fill('youtube.com/watch?v=sFG_1BkjmTw&si=discard')
    launch.click()
    iframe=p.locator('iframe')
    iframe.wait_for()
    assert '/embed/sFG_1BkjmTw?' in iframe.get_attribute('src')
    assert len(p.evaluate('fixture.opened')) == 0
    p.get_by_title('Вернуться к треку',exact=True).click()
    p.get_by_role('button',name='Меню трека',exact=True).click()
    p.get_by_role('menuitem',name='Локальный видеофон',exact=True).click()
    with p.expect_file_chooser() as picker: p.get_by_role('button',name='Выбрать видеофайл').click()
    picker.value.set_files(path)
    p.wait_for_function("document.querySelector('.local-video.showing video')?.muted")
    p.keyboard.press('Escape')
    p.keyboard.press('Escape')
    p.evaluate('fixture.player.positionMs=1800')
    p.wait_for_function("Math.abs(document.querySelector('video').currentTime-1.8)<.2")
    p.evaluate('fixture.player.pos=1');p.wait_for_function("!document.querySelector('video')")
    p.get_by_role('button',name='Меню трека',exact=True).click()
    p.get_by_role('menuitem',name='Локальный видеофон',exact=True).click()
    assert p.get_by_text(path.name,exact=True).count() == 0
    assert not p.locator('iframe').count()
    assert not errors, errors
    b.close()
    print('PASS: FullPlayer → Clips/Track Menu, in-player link, muted local file, seek, Escape, switch tracks, no stale binding')
