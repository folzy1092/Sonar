"""Cloud Chromium smoke of the real FullPlayer and its lyrics menu.

Install locked npm dependencies and Python Playwright, then run from windows/:
CHROME_PATH=/path/to/chromium python scripts/test-full-player.py
"""
import os
import re
import socket
import subprocess
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen
from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
HTML = """<!doctype html><meta charset="utf-8"><main></main><script type=module>
import { mount } from 'svelte'
import FullPlayer from '/src/player/FullPlayer.svelte'
import '/src/app.css'
import { player } from '/src/player/player.svelte'
import { lyrics } from '/src/lyrics/lyrics.svelte'
import { api } from '/src/lib/api'
import { tempo } from '/src/player/tempo.svelte'
import { offline } from '/src/lib/offline.svelte'
const t={ref:'sc:123',title:'Smoke test song',artist:'Test artist',artists:[],duration_ms:90000,album:null,cover_url:null,url:null,explicit:false,available:true}
let resolve, lookup=0, toggles=0
api.lyrics=()=>{lookup++;return new Promise(fn=>{resolve=fn})}
api.lyricsOffset=async()=>0; api.setLyricsOffset=async()=>{}; api.lyricsAnnotations=async()=>[]; api.setSetting=async()=>{}
player.toggle=()=>{toggles++}
player.tracks=[t]; player.order=[0]; player.playing=true
lyrics.status='none'; lyrics.ref=t.ref
tempo.hasTrack=true; tempo.rate=1.1; tempo.reverbOn=true; tempo.space=3
mount(FullPlayer,{target:document.querySelector('main')})
window.fixture={player, lyrics, offline, tempo, lookup:()=>lookup, toggles:()=>toggles, respond:outcome=>resolve?.({
  revision:2, refresh_outcome:outcome, lyrics:outcome==='found'?{source:'genius',isSynced:false,lines:[{time:0,duration:1,text:'A song line',isBackground:false}]}:null
})}
</script>"""


def exercise(page, width, height):
    page.set_viewport_size({'width':width, 'height':height})
    fs=page.locator('.fs')
    # A neutral UI must not remove colour from the cover, including the non-WebGL fallback.
    page.evaluate("document.documentElement.classList.add('neutral-cover')")
    expect(fs.locator(':scope > .bg')).to_have_css('filter', 'none',timeout=2000)
    page.evaluate("document.documentElement.classList.remove('neutral-cover')")
    play=page.get_by_role('button',name='Пауза',exact=True)
    view=page.get_by_role('button',name='Вид и текст',exact=True)
    expect(play).to_be_visible()
    page.mouse.move(150,150)
    page.clock.run_for(310)
    queue = fs.locator('.show-queue')
    queue.click()
    page.clock.run_for(310)
    expect(fs.locator('[data-queue-scroll]')).to_be_visible()
    fs.locator('.large-cover').click()
    expect(fs.locator('[data-queue-scroll]')).to_have_count(0, timeout=100)
    expect(queue).to_have_count(0)
    fs.locator('.quiet-player button.art').click()
    expect(queue).to_have_attribute('aria-pressed','false')
    queue.click()
    page.clock.run_for(310)
    queue.click()
    expect(fs.locator('[data-queue-scroll]')).to_have_count(0, timeout=100)
    expect(fs.get_by_text(re.compile('Blend в'))).to_have_count(0)
    page.clock.run_for(310)
    page.evaluate('document.activeElement.blur()')
    rect=play.bounding_box()
    page.mouse.move(rect['x']+8,rect['y']+8)
    page.clock.run_for(2499)
    expect(fs).not_to_have_class(re.compile('away'),timeout=200)
    page.clock.run_for(5)
    expect(fs).to_have_class(re.compile('away'),timeout=200)
    assert page.locator('footer').evaluate('el=>el.inert')
    expect(page.get_by_text('Smoke test song',exact=True).first).to_be_visible()
    page.mouse.click(rect['x']+8,rect['y']+8)
    assert page.evaluate('fixture.toggles()')==0
    expect(fs).not_to_have_class(re.compile('away'),timeout=500)
    view.click()
    dialog=page.get_by_role('dialog',name='Вид и текст')
    expect(dialog).to_be_visible()
    page.clock.run_for(2600)
    expect(fs).not_to_have_class(re.compile('away'),timeout=500)
    if not page.evaluate("fixture.lyrics.status==='ready'"):
        search=page.get_by_role('button',name='Найти текст заново')
        search.evaluate('button=>{button.click();button.click()}')
        expect(dialog.get_by_role('status').filter(has_text='Ищу текст…')).to_have_text('Ищу текст…')
        assert page.evaluate('fixture.lookup()')==1
        page.evaluate("fixture.respond('found')")
        page.wait_for_function("fixture.lyrics.status==='ready'")
        expect(dialog.get_by_role('status').filter(has_text='Ищу текст…')).to_have_text('Ищу текст…')
        page.clock.run_for(310)
        expect(dialog.get_by_role('status').filter(has_text='Текст найден')).to_have_text('Текст найден')
        page.clock.run_for(3001)
        expect(search).to_have_count(0)
        expect(dialog.get_by_text('Карточка со строками')).to_have_count(0)
    dialog.get_by_role('button',name='Подсветка текста',exact=False).click()
    expect(dialog.get_by_role('option',name='По словам')).to_be_disabled()
    page.keyboard.press('Escape')
    expect(dialog.get_by_role('option',name='По словам')).to_have_count(0)
    before=dialog.locator('.sample-line').evaluate('el=>getComputedStyle(el).fontSize')
    dialog.get_by_role('group',name='Размер текста').locator('button[aria-pressed=false]').first.click()
    assert dialog.locator('.sample-line').evaluate('el=>getComputedStyle(el).fontSize') != before
    offset=dialog.get_by_role('slider')
    offset.focus(); page.keyboard.press('ArrowRight')
    expect(offset).to_have_attribute('aria-valuenow','10')
    dialog.get_by_role('button',name='Сбросить смещение').click()
    expect(offset).to_have_attribute('aria-valuenow','0')
    page.keyboard.press('Escape')
    expect(dialog).to_have_count(0)
    expect(view).to_be_focused()
    page.clock.run_for(2700)
    expect(fs).not_to_have_class(re.compile('away'),timeout=500)
    page.evaluate('document.activeElement.blur();fixture.player.playing=false')
    page.clock.run_for(2505)
    expect(fs).not_to_have_class(re.compile('away'),timeout=500)
    page.evaluate('fixture.player.playing=true')
    page.clock.run_for(2505)
    expect(fs).to_have_class(re.compile('away'),timeout=500)
    page.keyboard.press('Tab')
    expect(fs).not_to_have_class(re.compile('away'),timeout=500)


def exercise_sound(page, locked):
    fs=page.locator('.fs')
    trigger=page.get_by_role('button',name='Скорость и тональность',exact=True)
    trigger.click()
    dialog=page.get_by_role('dialog',name='Скорость и тональность')
    expect(dialog).to_be_focused()
    page.clock.run_for(310)
    assert dialog.evaluate("""n=>{const r=n.getBoundingClientRect();
      return r.left>=7.99 && r.top>=7.99 && r.right<=innerWidth-7.99 && r.bottom<=innerHeight-7.99 }""")
    page.evaluate('document.activeElement.blur()')
    page.clock.run_for(2600)
    expect(fs).not_to_have_class(re.compile('away'))
    expect(dialog.get_by_role('switch',name=re.compile('Только для этого трека'))).to_be_visible()
    expect(dialog.get_by_role('switch',name='Менять тон со скоростью')).to_be_visible()
    keep=dialog.get_by_role('switch',name=re.compile('Сохранять скорость и тон'))
    keep.click()
    assert not page.evaluate('fixture.tempo.keep')
    speed=dialog.get_by_role('slider',name='Скорость',exact=True)
    speed.focus();page.keyboard.press('ArrowRight')
    assert abs(page.evaluate('fixture.tempo.rate')-1.11)<1e-8
    reset=dialog.get_by_role('button',name='Сбросить: Скорость')
    reset.focus()
    expect(reset.locator('.reset-note')).to_be_visible()
    page.keyboard.press('Enter')
    assert page.evaluate('fixture.tempo.rate')==1
    reverb=dialog.get_by_role('switch',name=re.compile('Реверберация'))
    if locked:
        expect(reverb).to_be_disabled()
        expect(dialog.get_by_role('slider',name='Реверберация')).to_have_count(0)
        expect(dialog.get_by_role('radio',name='3D')).to_be_disabled()
    else:
        expect(reverb).to_be_enabled()
        expect(dialog.get_by_role('slider',name='Реверберация')).to_have_count(1)
        expect(dialog.get_by_role('radio',name='3D')).to_be_enabled()
    dialog.get_by_role('button',name='Что значит D?').focus()
    expect(dialog.get_by_role('tooltip')).to_be_visible()
    page.keyboard.press('Escape')
    page.clock.run_for(310)
    expect(dialog).to_have_count(0)
    expect(trigger).to_be_focused()


def main():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        port=sock.getsockname()[1]
    origin=f'http://127.0.0.1:{port}'
    with tempfile.TemporaryDirectory(prefix='player-smoke-',dir=ROOT) as folder:
        (Path(folder)/'index.html').write_text(HTML, encoding='utf8')
        url=origin+'/'+Path(folder).name+'/index.html'
        server=subprocess.Popen(['node','node_modules/vite/bin/vite.js','--host','127.0.0.1','--port',str(port),'--strictPort'],cwd=ROOT)
        try:
            for _ in range(120):
                if server.poll() is not None: raise RuntimeError('Vite exited')
                try:
                    with urlopen(url, timeout=1): break
                except OSError: time.sleep(.2)
            with sync_playwright() as pw:
                browser=pw.chromium.launch(executable_path=os.getenv('CHROME_PATH'))
                for width,height,motion in ((1024,576,'no-preference'), (1280,720,'no-preference'), (1440,900,'no-preference'), (1536,864,'no-preference'), (1920,1080,'reduce')):
                    page=browser.new_page(locale='ru-RU',reduced_motion=motion)
                    errors=[]
                    page.route('**/*',lambda route: route.continue_() if route.request.url.startswith(origin+'/') else route.abort())
                    page.add_init_script("""(() => {
                      const get = HTMLCanvasElement.prototype.getContext
                      HTMLCanvasElement.prototype.getContext = function(kind,...args) {
                        return kind.startsWith('webgl') ? null : get.call(this,kind,...args)
                      }
                    })()""")
                    locked=width in (1024,1440,1536)
                    sub={'deep':not locked,'enforced':True,'tier':'free' if locked else 'deep'}
                    source='export const mySubscription=()=>('+repr(sub).replace('True','true').replace('False','false')+""")
export const myPaidSubscription=mySubscription, myRealSubscription=mySubscription
export const myQuotasOn=()=>!mySubscription().deep, deepReason=()=>null, quotaTestNote=()=>null
export const testFreeOn=()=>false, setTestFree=()=>{}, amDev=()=>false, myPaymentsOpen=()=>false
"""
                    page.route('**/src/lib/my-subscription.svelte.ts*', lambda route: route.fulfill(content_type='application/javascript',body=source))
                    page.on('pageerror',lambda error: errors.append(str(error)))
                    page.clock.install()
                    page.goto(url)
                    page.wait_for_function('!!window.fixture')
                    page.clock.pause_at(page.evaluate("Date.now()+100"))
                    exercise(page,width,height)
                    exercise_sound(page,locked)
                    assert not errors, errors
                    page.close()
                browser.close()
                print('PASS: FullPlayer, lyrics and sound panels in five viewport sizes, 100/125% equivalents, reduced motion, keyboard, Deep locks, no hidden hits or page errors')
        finally:
            server.terminate()
            try: server.wait(timeout=5)
            except subprocess.TimeoutExpired: server.kill();server.wait()


if __name__=='__main__': main()
