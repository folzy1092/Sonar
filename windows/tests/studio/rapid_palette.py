"""Десять переключений с возвратом к первой обложке. Порядок завершения загрузок контролируем вручную."""
import os
from playwright.sync_api import sync_playwright
from urllib.parse import urlsplit

base = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720}, reduced_motion='no-preference')
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/screens.html',wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded')
    page.evaluate('studio.setup()')
    page.wait_for_selector('.player-slot .artist')
    result = page.evaluate("""async () => {
      const {player}=fixture
      const {theme,coverInfo}=studio
      const frame=()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))
      const pending=[], Native=window.Image
      const source=Object.getOwnPropertyDescriptor(HTMLImageElement.prototype,'src')
      window.Image=function() {
        const img=new Native()
        Object.defineProperty(img,'src',{get(){return source.get.call(img)},set(value){
          if (!value.includes('/__late/')) { source.set.call(img,value); return }
          pending.at(-1).push(color=>{
            const canvas=document.createElement('canvas')
            canvas.width=canvas.height=64
            if(color) {
              const g=canvas.getContext('2d')
              g.fillStyle=color; g.fillRect(0,0,64,64)
            }
            source.set.call(img,canvas.toDataURL())
            return img.decode().then(frame)
          })
        }})
        return img
      }
      const path = i=>location.origin+'/__late/'+i+'.png'
      const show=async i=>{
        const pos=i+1
        pending.push([])
        player.tracks=player.tracks.map((t,j)=>j===pos?{...t,cover_url:path(i===9?0:i)}:t)
        player.pos=pos
        await frame()
        if(!pending.at(-1).length) throw Error('expected '+pos+' samples, got '+pending.length+' at '+player.current.cover_url+' req='+theme.req)
      }
      fixture.settings.set('appearance.animations',true)
      for(let i=0;i<10;i++) await show(i)
      const finish=(step,color)=>Promise.all(pending[step].map(send=>send(color)))
      await finish(9,'#1075eb')
      const chosen=JSON.stringify(theme.accent)
      for(let i=8;i>=0;i--) {
        await finish(i,'#e93d16')
        if(chosen!==JSON.stringify(theme.accent)) throw Error('stale '+i)
      }
      const cached=JSON.stringify((await coverInfo(path(0))).accent)
      const neutral=[]
      for(const color of ['#000000','#ffffff',null]) {
        await show(pending.length)
        await finish(pending.length-1,color)
        await frame()
        neutral.push(theme.accent)
      }
      window.Image=Native
      return {chosen,cached,neutral}
    }""")
    print(result, errors)
    assert not errors
    assert result['chosen'] != 'null' and result['chosen'] == result['cached']
    assert result['neutral'] == [None,None,None]
    browser.close()
