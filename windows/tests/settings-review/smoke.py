"""Actual App.svelte using existing local fixture and harmless API stubs. Run with Vite localhost and Chromium. No native Tauri actions or real accounts."""
from playwright.sync_api import sync_playwright
import json, os
from pathlib import Path
BASE=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5199').rstrip('/')
WIDTHS=[(1280,720),(1340,1240),(1240,900),(1920,1080)]
STATES=[('dark','classic','warm','titlebar'),('light','classic','cold','titlebar'),('dark','sonar','cold','sonar'),('light','sonar','warm','titlebar')]
INIT='''async()=>{
 const [{settings},{theme},{settingsPanel,NAV,navSub},{api},{router},{player},{wave}]=await Promise.all([
 import('/src/lib/settings.svelte.ts'),import('/src/theme/theme.svelte.ts'),import('/src/pages/settings-section.svelte.ts'),import('/src/lib/api.ts'),import('/src/app/router.svelte.ts'),import('/src/player/player.svelte.ts'),import('/src/player/my-wave.svelte.ts')]);
 window.audit={settings,theme,settingsPanel,NAV,navSub,api,router,player,wave};
 api.servicesStatus=async()=>Object.fromEntries(['soundcloud','yandex','youtube','spotify'].map(k=>[k,{connected:true,name:'Тестовый пользователь очень длинное имя',premium:k==='yandex',avatar_url:null}]));
}'''
SEED='''([mode,style,cover,tab])=>{const {settings,theme,player,router,settingsPanel}=audit;fixture.setup(mode);theme.applyStyle(style);settings.set('general.language','ru');settings.set('tabs.style',tab);settings.set('tabs.position','left');settings.set('appearance.cover_theme',true);settings.set('appearance.glass',true);settings.set('appearance.opacity',15);const col=cover==='warm'?'#481417':'#163b65';const img='data:image/svg+xml,'+encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" width="256" height="256"><rect width="256" height="256" fill="${col}"/><circle cx="98" cy="98" r="60" fill="#d5bba0"/></svg>`);player.tracks=player.tracks.map(t=>({...t,cover_url:img}));settingsPanel.close();router.go('home');}'''
GEOMETRY='''e=>{const r=e.getBoundingClientRect();const v={left:r.left,right:r.right,top:r.top,bottom:r.bottom};const candidates=[...e.querySelectorAll('button,input,select,[role=button]')].filter(x=>{const q=x.getBoundingClientRect(),s=getComputedStyle(x);return q.width>0&&q.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!x.closest('[inert]')});return {width:e.clientWidth,scrollWidth:e.scrollWidth,clipped:candidates.filter(x=>x.scrollWidth>x.clientWidth+3).map(x=>({text:(x.textContent||'').trim().slice(0,60),width:x.clientWidth,scrollWidth:x.scrollWidth})),small:candidates.filter(x=>{let q=x.getBoundingClientRect();return q.width<24&&q.height<24}).map(x=>({text:(x.getAttribute('aria-label')||x.textContent||'').trim().slice(0,45),size:[x.clientWidth,x.clientHeight]}))}}'''
failures=[]
shots=os.environ.get("SONAR_SHOTS")
if shots: Path(shots).mkdir(parents=True,exist_ok=True)
def log(obj):
 print(json.dumps(obj,ensure_ascii=False),flush=True)
 if obj.get("event")=="failure" or obj.get("passAA") is False or (obj.get('event')=='navigate' and obj.get('active') is False) or (obj.get('event')=='context-click' and obj.get('active') is True) or obj.get('ok') is False or obj.get("closed") is False or obj.get("pageErrors"): failures.append(obj)
def shot(page,context,label):
 if shots: page.screenshot(path=str(Path(shots)/("-".join(map(str,context))+"-"+label+".png")))
def diag(p,where,context):
 roots=p.locator('.panel.open .main .scroll' if where.startswith('settings:') else 'main.card > .scroll')
 if roots.count(): log({'event':'geometry','where':where,'state':context,**roots.first.evaluate(GEOMETRY)})
with sync_playwright() as pw:
 def launch(): return pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--no-sandbox','--disable-gpu','--disable-webgl','--disable-dev-shm-usage','--single-process','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
 for w,h in WIDTHS[int(os.environ.get('SONAR_WIDTH_START','0')):int(os.environ.get('SONAR_WIDTH_COUNT','4'))]:
  for state in STATES[int(os.environ.get('SONAR_STATE_START','0')):int(os.environ.get('SONAR_STATE_COUNT','4'))]:
   context=[w,h,*state]; errors=[];blocked=[]; p=None; browser=None
   try:
    browser=launch();p=browser.new_page(viewport={'width':w,'height':h}, locale='ru-RU', reduced_motion='reduce')
    p.route('**/*',lambda r:r.continue_() if r.request.url.startswith(BASE) or r.request.url.startswith('data:') else r.abort())
    p.on('pageerror',lambda e:errors.append(str(e)));p.on('requestfailed',lambda r: blocked.append(r.url) if r.url.startswith(BASE) else None)
    p.goto(BASE+'/tests/full-player-polish/smoke.html',wait_until='commit',timeout=90000);p.wait_for_function('!!window.fixture',timeout=90000);p.evaluate(INIT);p.evaluate(SEED,list(state));p.locator('.hero .listen').wait_for(timeout=15000)
    p.wait_for_timeout(900);log({'event':'home','state':context,'primary':p.locator('.hero .listen').evaluate('e=>[getComputedStyle(e).color,getComputedStyle(e).backgroundColor]')});diag(p,'home',context);shot(p,context,'home')
    ratio=p.locator('.hero .listen').evaluate('''e=>{const c=document.createElement('canvas');c.width=c.height=1;const g=c.getContext('2d',{willReadFrequently:true});const s=getComputedStyle(e);function read(v){g.clearRect(0,0,1,1);g.fillStyle=v;g.fillRect(0,0,1,1);return [...g.getImageData(0,0,1,1).data]}const a=read(s.color),b=read(s.backgroundColor);const f=a.slice(0,3).map((v,i)=>v*a[3]/255 + b[i]*(1-a[3]/255));const lum=x=>x.map(v=>v/255).map(v=>v<=.04045?v/12.92:((v+.055)/1.055)**2.4).reduce((sum,v,i)=>sum+v*[.2126,.7152,.0722][i],0);return (Math.max(lum(f),lum(b.slice(0,3)))+.05)/(Math.min(lum(f),lum(b.slice(0,3)))+.05)}''');log({'event':'contrast','state':context,'ratio':ratio,'passAA':ratio>=4.5})
    # settings accessed through actual gear, then real sidebar buttons, no invoking actions which mutate account/financial data.
    gear=p.get_by_role('button',name='Настройки',exact=True).filter(visible=True).first
    gear.click(timeout=5000);p.locator('.panel.open').wait_for(timeout=5000)
    p.locator('.panel.open nav.side button.me').click(timeout=5000)
    log({'event':'navigate','state':context,'title':'Профиль','active':p.locator('.panel.open nav.side button.me').evaluate('e=>e.classList.contains("on")')});diag(p,'settings:Профиль',context)
    nav=p.locator('.panel.open nav.side button.item:not([disabled])'); titles=nav.evaluate_all('es=>es.map(e=>e.textContent.trim())');
    for i,title in enumerate(titles):
     n=nav.nth(i); n.scroll_into_view_if_needed(); n.click(timeout=5000);p.wait_for_timeout(150)
     active=n.evaluate('e=>e.classList.contains("on")');log({'event':'navigate','state':context,'title':title,'active':active});diag(p,'settings:'+title,context)
     if title in ('Вид','Стиль','Сервисы','Статистика','Плеер','Сообщество'): shot(p,context,f'settings-{i}')
     if title=='Sonar Deep': log({'event':'deep-icon','state':context,'ok':p.locator('.panel.open nav.side button.item.on svg.i-deep').count()==1})
     if title=='Оверлей':
      dots=p.locator('.panel.open .scheme .dots > button.dot')
      if dots.count():
       boxes=dots.evaluate_all('es=>es.map(e=>{const r=e.getBoundingClientRect();return [r.width,r.height]})')
       log({'event':'monitor-targets','state':context,'boxes':boxes,'ok':len(boxes)==9 and all(w>=23.9 and h>=23.9 for w,h in boxes)})
    # Actual keyboard navigation and a benign settings control: no account / destructive buttons.
    look=p.locator('.panel.open nav.side button.item').filter(has_text='Вид').first
    if look.count() and look.is_visible():
     look.click();p.wait_for_timeout(100)
     tile=p.locator('.panel.open button.theme-tile,.panel.open button.theme').first
     if tile.count() and tile.is_visible():
      tile.click(button='right');p.wait_for_timeout(120);log({'event':'context-click','state':context,'active':tile.evaluate('e=>e.matches(":active")'),'transform':tile.evaluate('e=>getComputedStyle(e).transform')});
     p.keyboard.press('Tab');log({'event':'keyboard-focus','state':context,'focus':p.evaluate('document.activeElement?.outerHTML.slice(0,180)')})
    p.keyboard.press('Escape');log({'event':'escape','state':context,'closed':p.locator('.panel.open').count()==0})
    if p.locator('.shell .titlebar').count():
     gear.click(timeout=5000);p.locator('.panel.open').wait_for(timeout=5000);rect=p.locator('.shell .titlebar').bounding_box();p.mouse.click(rect['x']+rect['width']/2,rect['y']+rect['height']/2);p.wait_for_timeout(100);log({'event':'header-close','state':context,'closed':p.locator('.panel.open').count()==0})
    # The browser fixture checks the preference intent, not WebView2 native zoom.
    p.evaluate("audit.settings.set('appearance.scale_window',100)")
    p.keyboard.press('Control+='); after_plus=p.evaluate("audit.settings.get('appearance.scale_window')")
    p.keyboard.press('Control+-'); after_minus=p.evaluate("audit.settings.get('appearance.scale_window')")
    p.keyboard.press('Control+0'); after_reset=p.evaluate("audit.settings.get('appearance.scale_window')")
    log({'event':'scale-shortcuts','state':context,'ok':[after_plus,after_minus,after_reset]==[110,100,100]})
    # visible top navigation, semantic tabs and main player route. Only navigational actions, never actual account operations.
    for n in p.locator('.shell nav.tabs button.tab,.shell nav.rail button.item:not(.gear)').all():
     if n.is_visible():
      title=n.get_attribute('title') or n.get_attribute('aria-label') or n.inner_text();n.click(timeout=5000);p.wait_for_timeout(150);log({'event':'tab','state':context,'title':title});diag(p,'tab:'+title,context)
      if title=='Медиатека':
       buttons=p.locator('button.more[title],button.more[aria-label]').filter(visible=True)
       if buttons.count():
        sizes=buttons.evaluate_all('es=>es.map(e=>{const r=e.getBoundingClientRect();return [r.width,r.height]})')
        log({'event':'library-targets','state':context,'sizes':sizes,'ok':all(w>=24 and h>=24 for w,h in sizes)})
    log({'event':'end','state':context,'pageErrors':errors,'localFailures':blocked[:10]})
   except Exception as e:log({'event':'failure','state':context,'error':str(e)[:800],'pageErrors':errors[:10]})
   finally:
    if p:
     try:p.close()
     except:pass
    if browser:
     try:browser.close()
     except:pass
if failures: raise AssertionError(f'{len(failures)} failed checks; inspect the JSON lines above')
