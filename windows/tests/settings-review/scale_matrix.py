"""Renderer geometry at physical size / zoom equivalent. Does not claim native DPI/Windows zoom."""
import itertools, json, os
from pathlib import Path
from playwright.sync_api import sync_playwright
from interactions import seed

NAV = ('default','compact','floating','notch','titlebar','sonar')
SIZES=((800,720),(1366,768),(1920,1080),(3000,1600))
ZOOM=(1,1.25,1.5)
STYLE=('classic','sonar')
MEASURE="""async()=>{const p=document.querySelector('.panel.open'),s=p.querySelector('.main .scroll');
const rows=[];
for(const b of p.querySelectorAll('nav.side button:is(.me,.item):enabled')){
 b.click();await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
 const title=p.querySelector('.page h1')?.textContent;
 const visible=e=>e.getClientRects().length&&!e.closest('[inert]');
 const boxes=[...s.querySelectorAll('button,input,select')].filter(visible)
 rows.push({sub:sp.sub,title,selected:b.classList.contains('on'),overflow:s.scrollWidth-s.clientWidth,
 small:boxes.filter(e=>{const r=e.getBoundingClientRect();return r.width>0&&r.height>0&&r.width<24&&r.height<24}).map(e=>e.getAttribute('aria-label')||e.title||e.textContent?.trim()).slice(0,5)})
}return {rows,search:p.querySelector('input[type=search]').getBoundingClientRect().width,documentOverflow:document.documentElement.scrollWidth-innerWidth}}"""
with sync_playwright() as pw:
 br=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--disable-dev-shm-usage'])
 p=br.new_page(viewport={'width':1366,'height':768},locale='ru-RU',reduced_motion='reduce')
 seed(p)
 # Exercise the monitor diagram from its first animation frame. A centered
 # zero-width parent used to put the right-most native-looking targets outside
 # the panel until its independent width transition caught up.
 p.set_viewport_size({'width':640,'height':576})
 p.emulate_media(reduced_motion='no-preference')
 p.evaluate("theme.applyStyle('sonar');fixture.settings.set('appearance.animations',true)")
 for _ in range(3):
    p.evaluate("sp.show('system','general')")
    spill=p.evaluate('''async()=>{sp.show('player','overlay');let max=0, seen=false;
        for(let i=0;i<30;i++){await new Promise(r=>requestAnimationFrame(r));
          const s=document.querySelector('.panel.open .scroll');seen ||= !!s.querySelector('.scheme .tile');
          max=Math.max(max,s.scrollWidth-s.clientWidth)}
        return [seen,max]}''')
    assert spill[0] and spill[1]<=2,('overlay first frames',spill)
 bad=[];n=0;small=set()
 for i,((w,h),z,mode) in enumerate(itertools.product(SIZES,ZOOM,('dark','light'))):
    width=round(w/z);height=round(h/z)
    p.set_viewport_size({'width':width,'height':height})
    style=STYLE[(i//2)%2];nav=NAV[(i//2)%len(NAV)]
    p.emulate_media(reduced_motion='reduce' if i%2 else 'no-preference')
    p.evaluate("""([mode,style,nav,i])=>{
      const s=fixture.settings;theme.applyStyle(style);s.set('general.language',i%3===0?'de':'ru');
      s.set('appearance.mode',mode);s.set('tabs.style',nav);s.set('tabs.position',['top','bottom','left','right'][i%4]);
      s.set('appearance.font_size',20);s.set('appearance.animations',i%4!==0);
      s.set('appearance.cover_theme',true);
      const color=i%2?'#923b20':'#24608f';
      const img='data:image/svg+xml,'+encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32"><rect width="32" height="32" fill="'+color+'"/></svg>');
      fixture.player.tracks=fixture.player.tracks.map(t=>({...t,cover_url:img}))
    }""",[mode,style,nav,i])
    r=p.evaluate(MEASURE)
    assert len(r['rows'])==23
    errs=[(x['sub'],x['overflow'],x['selected']) for x in r['rows'] if not x['selected'] or x['overflow']>2]
    for x in r['rows']:
      for t in x['small']:small.add((x['sub'],t))
    if r['search']<24 or errs:bad.append([w,z,mode,r['search'],errs])
    print(json.dumps({'size':[w,h],'scale':z,'theme':mode,'style':style,'tabs':nav,'pages':len(r['rows']),'errors':errs,'search':r['search'],'small':[(x['sub'],x['small']) for x in r['rows'] if x['small']]},ensure_ascii=False),flush=True)
    n+=len(r['rows'])
    if os.getenv('SONAR_SHOTS') and i in (0,5,6,11,12,17,18,23):
       p.evaluate("sp.show('player','audio')");p.wait_for_timeout(250)
       folder=Path(os.environ['SONAR_SHOTS']);folder.mkdir(parents=True,exist_ok=True)
       p.screenshot(path=str(folder/f'{w}-{z}-{mode}.png'))
 print('page observations',n,'geometry failures',bad,'small targets',sorted(small))
 br.close()
 assert not bad,bad
