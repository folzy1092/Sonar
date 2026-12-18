"""Exercise the actual track menu in Chromium, using only fake recipients.

From windows/, install the locked npm dependencies and Python Playwright, then
run python scripts/test-track-menu.py. Set CHROME_PATH for a non-default browser.
"""
import os
import socket
import subprocess
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen
from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
HTML = """<!doctype html><meta charset="utf-8">
<button id="trigger" style="position:fixed;bottom:10px;left:8px">⋮</button><main></main><aside></aside>
<script type="module">
import { mount } from 'svelte'
import Menu from '/src/app/TrackMenu.svelte'
import '/src/app.css'
import { trackMenu } from '/src/lib/menu.svelte'
import { friends } from '/src/lib/friends.svelte'
import { inbox } from '/src/lib/inbox.svelte'
import { dmLive } from '/src/lib/dm/dm-live.svelte'
import { offline } from '/src/lib/offline.svelte'
import { library } from '/src/lib/library.svelte'
import { downloads } from '/src/lib/downloads.svelte'
import { themeFrom, contrast } from '/src/theme/palette'
import FixedTempoBadge from '/src/player/FixedTempoBadge.svelte'
import { player } from '/src/player/player.svelte'
import { wave } from '/src/player/my-wave.svelte'
import { blendAnalysis } from '/src/player/blend/analyze.svelte'
import { api } from '/src/lib/api'
import { toast } from '/src/lib/toast.svelte'
import { fixedTempoWave } from '/src/player/blend/fixed-tempo-wave.svelte'
const t={ref:'sc:123',title:'Title'.repeat(45),artist:'Artist'.repeat(20),artists:[],duration_ms:90000,album:null,cover_url:null,url:null,explicit:false,available:true}
const trigger=document.querySelector('#trigger')
const track=n=>({...t,ref:'sc:'+n})
let launched=0, note='', waiting, mode='ok'
api.cacheTracks=async()=>{}
toast.show=(text)=>{note=text}
player.tracks=[t,track(8),track(9)];player.order=[0,1,2];player.context='favorites'
player.fixedTempoSeedRate=async()=>1
player.launchFixedTempo=async(seed,next,scope)=>{
 launched++;player.tracks=[seed,...next];player.order=[0,1,2];player.context=scope;return true
}
player.endFixedTempo=()=>{player.context='favorites'}
Object.defineProperty(player,'fixedTempoPlaying',{get:()=>150})
blendAnalysis.request=async ref=>({ref,bpm:150,bpmConf:.9,gridStable:true,bars:{energy:[.7],low:[.6],onsets:[.5],mid:[.5]}})
wave.seedCandidates=async()=>mode==='none'?[]:mode==='slow'?new Promise(r=>waiting=r):[track(51),track(52)]
mount(FixedTempoBadge,{target:document.querySelector('aside')})
Object.defineProperty(inbox,'usable',{get:()=>true}); Object.defineProperty(dmLive,'usable',{get:()=>true})
let count=0, finish
friends.refresh=()=>new Promise(resolve=>{finish=resolve})
inbox.suggest=async()=>{ count++ }; dmLive.open=async()=>{ count++;return 'mock' }; dmLive.send=async()=>true
library.load=async()=>{}
mount(Menu,{target:document.querySelector('main')})
trigger.onclick=()=>trackMenu.openAt({track:t},trigger)
window.demo={theme:(light)=>{
 const root=document.documentElement;root.classList.toggle('light',light)
 Object.entries(themeFrom([91,145,213],'classic',light).vars).forEach(([k,v])=>root.style.setProperty(k,v))
},contrast,tempo:{wave:fixedTempoWave,mode:v=>mode=v,complete:()=>waiting?.([track(51),track(52)]),queue:()=>player.upNext.map(t=>t.ref),launched:()=>launched,note:()=>note},offline,downloads,t,trackMenu,friends,finish:n=>{
 friends.trouble=n<0?'error':null;friends.list=n<0?null:Array.from({length:n},(_,i)=>({username:'mock'+i,display_name:'Friend #'+i})); finish?.()
},count:()=>count}
</script>"""
BOUND = """() => {let r=document.querySelector('[role=menu]').getBoundingClientRect();
 return r.left>=7.99 && r.top>=7.99 && r.right<=innerWidth-7.99 && r.bottom<=innerHeight-7.99 &&
 Math.abs(r.bottom-(document.querySelector('#trigger').getBoundingClientRect().top-4))<1.1}"""

def exercise(page, zoom):
    page.set_viewport_size({'width':int(800/zoom), 'height':int(540/zoom)})
    page.evaluate('demo.friends.list=null;demo.friends.trouble=null')
    page.locator('#trigger').click()
    row = page.locator('[data-open=suggest]')
    row.focus()
    scroll = page.locator('.scroll').evaluate('el=>el.scrollTop')
    row.click()
    expect(page.locator('.back')).to_be_focused()
    expect(page.locator('[role=status]')).to_be_visible()
    page.wait_for_function(BOUND)
    page.evaluate('demo.finish(-1)')
    page.locator('.scroll button').click()
    expect(page.locator('.scroll button')).to_have_count(0)
    page.evaluate('demo.finish(50)')
    buttons = page.locator('.lists button')
    expect(buttons).to_have_count(50)
    page.wait_for_function(BOUND)
    expect(page.locator('.back')).to_be_focused()
    page.keyboard.press('End')
    expect(buttons.last).to_be_focused()
    assert buttons.last.evaluate("b=>b.getBoundingClientRect().bottom<=document.querySelector('[role=menu]').getBoundingClientRect().bottom")
    page.keyboard.press('Escape')
    expect(row).to_be_focused()
    assert abs(page.locator('.scroll').evaluate('el=>el.scrollTop')-scroll)<=1
    row.click()
    before = page.evaluate('demo.count()')
    buttons.first.evaluate('b=>{b.click();b.click()}')
    assert page.evaluate('demo.count()')==before+1

def main():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        port=sock.getsockname()[1]
    origin=f'http://127.0.0.1:{port}'
    with tempfile.TemporaryDirectory(prefix='menu-test-',dir=ROOT) as folder:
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
                browser=pw.chromium.launch(executable_path=os.getenv('CHROME_PATH'),args=['--disable-gpu','--renderer-process-limit=1'])
                page=browser.new_page(locale='ru-RU')
                page.route('**/*',lambda route: route.continue_() if route.request.url.startswith(origin+'/') else route.abort())
                errors=[]
                page.on('pageerror', lambda error: errors.append(str(error)))
                page.goto(url)
                page.wait_for_function('!!window.demo')
                for light in (False, True):
                    page.evaluate('light=>demo.theme(light)',light)
                    for zoom in (1,1.25,1.5): exercise(page,zoom)
                    page.locator('#trigger').click()
                    expect(page.get_by_role('menu')).to_be_visible()
                    values = page.evaluate("""() => {
                      const canvas=document.createElement('canvas'), ctx=canvas.getContext('2d',{willReadFrequently:true})
                      const rgb=c=>{ctx.clearRect(0,0,1,1);ctx.fillStyle=c;ctx.fillRect(0,0,1,1);return Array.from(ctx.getImageData(0,0,1,1).data.slice(0,3))}
                      const menu=document.querySelector('[role=menu]'), bg=rgb(getComputedStyle(menu).backgroundColor)
                      return ['.meta b','.meta span','.item'].map(q=>demo.contrast(bg,rgb(getComputedStyle(menu.querySelector(q)).color)))
                    }""")
                    assert min(values)>=4.5, (light,values)
                    print('Classic', 'Light' if light else 'Dark', 'heading/secondary/item contrast:', [round(v,2) for v in values])
                    page.keyboard.press('Escape')
                    pending_cover=[]
                    image=origin+'/late-cover.png'
                    page.route(image,lambda route: pending_cover.append(route))
                    page.evaluate('url=>demo.t.cover_url=url', image)
                    page.locator('#trigger').click()
                    expect(page.get_by_role('menu')).to_be_visible()
                    page.wait_for_timeout(100)
                    assert pending_cover, 'Cover request did not reach the stub'
                    page.keyboard.press('Escape')
                    pending_cover[0].abort()
                    expect(page.get_by_role('menu')).to_have_count(0)
                    page.unroute(image)
                    page.evaluate('demo.t.cover_url=null')
                page.evaluate('demo.friends.list=[]')
                page.locator('#trigger').click()
                share,send=page.locator('[data-open=share]'),page.locator('[data-open=send]')
                share.click(); send.click()
                expect(page.locator('.lists .none')).to_be_visible()
                page.keyboard.press('Escape');expect(send).to_be_focused()
                page.keyboard.press('Escape');expect(share).to_be_focused()
                page.locator('[data-open=downloads]').click()
                expect(page.locator('.back')).to_be_focused()
                expect(page.locator('.scroll button')).to_have_count(1)
                page.keyboard.press('Escape');page.keyboard.press('Escape')
                expect(page.locator('#trigger')).to_be_focused()
                page.evaluate('demo.offline.on=true')
                page.locator('#trigger').click()
                expect(page.locator('[data-open=downloads]')).to_have_count(0)
                page.evaluate("demo.downloads.queue={paused:false,done:0,left:1,jobs:{'sc:123':{state:'active'}}}")
                downloads=page.locator('[data-open=downloads]')
                expect(downloads).to_be_visible()
                downloads.click()
                expect(page.locator('.scroll [role=status]')).to_have_text('Скачивается')
                expect(page.locator('.scroll button')).to_have_text('Отменить скачивание')
                page.keyboard.press('Escape');page.keyboard.press('Escape')
                page.evaluate("""Object.assign(demo.t,{artists:[1,2,3,4].map(n=>({ref:'artist:'+n,name:'Artist '+n})),cover_url:'https://invalid.example/cover.png'});demo.offline.on=false;
                    demo.downloads.queue={paused:false,done:1,left:0,jobs:{}};demo.downloads.refs=new Set(['sc:123'])""")
                page.locator('#trigger').click();downloads.click()
                expect(page.locator('.scroll button')).to_have_count(6)
                expect(page.locator('.scroll button').first).to_have_text('Удалить из скачанного')
                page.keyboard.press('Escape');page.keyboard.press('Escape')
                page.evaluate("""demo.friends.list=[{username:'only',display_name:'Only friend'}]""")
                page.locator('#trigger').click();page.locator('[data-open=suggest]').click()
                expect(page.locator('.lists button')).to_have_count(1)
                page.keyboard.press('Escape');page.keyboard.press('Escape')
                page.evaluate("""demo.trackMenu.open({track:demo.t},innerWidth-3,innerHeight-5,document.querySelector('#trigger'))""")
                expect(page.get_by_role('menu')).to_be_visible()
                assert page.get_by_role('menu').evaluate("el=>el.getBoundingClientRect().left>100")
                page.keyboard.press('Escape');expect(page.locator('#trigger')).to_be_focused()
                page.locator('#trigger').click()
                page.locator('#trigger').evaluate('el=>el.remove()')
                expect(page.get_by_role('menu')).to_have_count(0)
                # Real fixed-tempo adapter + menu, with synth analysis and the native player boundary mocked.
                page.evaluate("document.querySelector('aside').style.position='fixed';demo.t.cover_url=null")
                assert not page.locator('#trigger').count()
                page.evaluate("""(() => {
                  const trigger=document.createElement('button');trigger.id='tempo-open';
                  trigger.style='position:fixed;bottom:10px;left:8px';trigger.onclick=()=>demo.trackMenu.openAt({track:demo.t},trigger);
                  document.body.append(trigger)
                })()""")
                toggle=page.locator('#tempo-open')
                launch=page.get_by_role('menuitem',name='В темпе трека',exact=True)
                page.evaluate('demo.offline.on=false;demo.tempo.mode("none")')
                before=page.evaluate('demo.tempo.queue()')
                toggle.evaluate('el=>el.click()'); launch.click()
                page.wait_for_function("demo.tempo.wave.status==='no-matches'")
                assert page.evaluate('demo.tempo.queue()')==before
                assert page.evaluate('demo.tempo.note()')=='Нет треков, которые подходят по темпу'
                page.evaluate('demo.tempo.mode("slow")')
                toggle.evaluate('el=>el.click()'); launch.click()
                page.wait_for_function("demo.tempo.wave.status==='loading'")
                toggle.evaluate('el=>el.click()')
                page.get_by_role('menuitem',name='Отменить подбор по темпу',exact=True).click()
                page.evaluate('demo.tempo.complete()')
                assert page.evaluate('demo.tempo.launched()')==0
                page.evaluate('demo.tempo.mode("ok")')
                toggle.evaluate('el=>el.click()'); launch.click()
                expect(page.locator('aside [role=status]')).to_have_text('В темпе трека · 150 BPM')
                assert page.evaluate('demo.tempo.launched()')==1
                page.locator('aside').get_by_role('button',name='Выйти из режима темпа').click()
                expect(page.locator('aside [role=status]')).to_have_count(0)
                assert page.evaluate('demo.tempo.queue()')==['sc:51','sc:52']
                assert not errors, errors
                browser.close()
                print('PASS: 3 viewport scales; 0/1/50 friends, retry, focus, scroll, double-send, offline/cached files, four artists, context point, lost anchor, fixed tempo activation/cancel/no match/BPM/exit')
        finally:
            server.terminate()
            try: server.wait(timeout=5)
            except subprocess.TimeoutExpired: server.kill();server.wait()
if __name__=='__main__': main()
