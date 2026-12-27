"""Fresh Chromium per trial. --functional checks the actual view; --bench produces one JSON row per run.
Start Vite for this checkout, then set SCROLL_BASE and CHROME_PATH. No media or external requests.
RSS and private RSS are Linux renderer-process metrics, not Windows WebView2 working set/commit.
"""
import argparse,json,os
from pathlib import Path
from playwright.sync_api import sync_playwright

base=os.environ.get('SCROLL_BASE','http://127.0.0.1:5173').rstrip('/')
p=argparse.ArgumentParser()
p.add_argument('--functional',action='store_true')
p.add_argument('--bench',action='store_true')
p.add_argument('--end',action='store_true')
p.add_argument('--compare',help='optional baseline fixture origin; alternate order before/after')
p.add_argument('--trials',type=int,default=3)
p.add_argument('--scene',choices=['queue','long','lyrics','library'],action='append')
args=p.parse_args()
assert args.functional or args.bench or args.end

def system(cdp):
    ps=[x for x in cdp.send('SystemInfo.getProcessInfo')['processInfo'] if x['type']=='renderer']
    cpu=sum(x['cpuTime'] for x in ps)
    rss=private=0
    for x in ps:
        try: lines=Path('/proc/%s/smaps_rollup'%x['id']).read_text().splitlines()
        except OSError: return dict(cpu=cpu,load_1m=os.getloadavg()[0],renderers=len(ps),rss_mib=None,private_rss_mib=None)
        for ln in lines:
            if ln.startswith('Rss:'): rss+=int(ln.split()[1])
            if ln.startswith(('Private_Clean:','Private_Dirty:','Private_Hugetlb:')): private+=int(ln.split()[1])
    return dict(cpu=cpu,load_1m=os.getloadavg()[0],renderers=len(ps),rss_mib=round(rss/1024,2),private_rss_mib=round(private/1024,2))

def run(pw,scene,trial,kind,base=base,variant='current'):
    long=scene=='long'
    n=1500 if long else 500
    key='queue' if long else scene
    b=pw.chromium.launch(executable_path=os.environ.get('CHROME_PATH'),args=['--disable-gpu','--disable-dev-shm-usage','--no-proxy-server'])
    try:
        page=b.new_page(locale='ru-RU',viewport=dict(width=1440,height=1240),device_scale_factor=1)
        media=[]
        def intercept(r):
            if r.request.resource_type=='media':
                media.append(True)
                r.abort()
            elif r.request.url.startswith(base+'/'): r.continue_()
            else: r.abort()
        page.route('**/*',intercept)
        errors=[]
        page.on('pageerror',lambda e: errors.append(str(e)))
        duplicate,benchmark=(1,'') if kind=='functional' else (0,'1')
        page.goto(f'{base}/tests/player-scroll/probe.html?scene={key}&n={n}&duplicate={duplicate}&bench={benchmark}',wait_until='commit',timeout=90000)
        page.wait_for_function('!!window.probe',timeout=90000)
        if key=='library':
            page.get_by_role('button',name='Все плейлисты',exact=True).click()
        if key=='full': page.locator('.show-queue').click()
        selector={'player':'section[data-queue-scroll]','full':'[data-queue-scroll]','library':'#lib','lyrics':'.lyrics .scroller','queue':'[data-queue-scroll]'}[key]
        box=page.locator(selector)
        box.wait_for()
        page.evaluate('document.fonts.ready')
        page.wait_for_timeout(1200)
        assert not errors,errors
        assert box.evaluate('e=>e.scrollHeight>e.clientHeight'),key
        def visible():
            return box.evaluate("""e=>{const b=e.getBoundingClientRect();
                const row=document.elementFromPoint(b.x+b.width*.5,b.y+30)?.closest('[data-queue-entry]');
                return [row?.dataset.queueEntry, row && Math.round(row.getBoundingClientRect().top-b.top)]}""")
        def same(place):
            got=visible()
            assert place[0] and got[0]==place[0] and abs(got[1]-place[1])<=1, (scene,place,got)
        if kind=='functional':
            # Beyond the initially mounted 36-row window: restoring just a pixel offset would clamp.
            for _ in range(12):
                if box.evaluate('e=>e.scrollHeight-e.clientHeight>=11787'): break
                box.evaluate('e=>e.scrollTop=e.scrollHeight')
                page.wait_for_timeout(120)
            box.evaluate('e=>e.scrollTop=11787')
            page.wait_for_timeout(200)
            top=box.evaluate('e=>e.scrollTop')
            assert top==11787,top
            place=visible(); assert place[0], place
            if key=='player':
                assert box.evaluate('e=>e.tabIndex===0')
                box.focus(); box.press('ArrowDown'); page.wait_for_timeout(300)
                y=box.evaluate('e=>e.scrollTop'); place=visible()
                assert y>top
                page.evaluate('probe.reopen()'); page.wait_for_timeout(400)
                same(place)
            if key=='full':
                page.locator('.large-cover').click()
                assert box.count()==0
                page.locator('.quiet-player .art').click()
                for _ in range(3):
                    page.locator('.show-queue').click()
                    box.wait_for(); page.wait_for_timeout(100)
                    same(place)
                    assert box.evaluate('e=>document.activeElement===e')
                    page.keyboard.press('Escape')
                    page.wait_for_function("!document.querySelector('[data-queue-scroll]')")
                    assert page.locator('.show-queue').evaluate('e=>document.activeElement===e')
                assert not page.evaluate('probe.commands')
            if key=='queue':
                page.get_by_role('tab',name='Текст',exact=True).click()
                page.get_by_role('tab',name='Очередь',exact=True).click()
                page.wait_for_timeout(300)
                restored=box.evaluate('e=>e.scrollTop')
                print(f'queue -> lyrics -> queue: {top} -> {restored}; occurrence/offset {place} -> {visible()}',flush=True)
                same(place)
                page.evaluate('probe.reopen()');page.wait_for_timeout(300)
                same(place)
                assert box.evaluate('e=>e.querySelectorAll(".row-slot").length')>50
                # Abrupt programmatic navigation has no pointer/key/scrollend to capture a row.
                # Dispatch the last scroll then unmount in the same task (idle hasn't fired).
                box.evaluate('e=>{e.scrollTop=950;e.dispatchEvent(new Event("scroll"));probe.reopen()}')
                page.wait_for_timeout(300)
                assert abs(box.evaluate('e=>e.scrollTop')-950)<=1
                page.evaluate('probe.player.entryIds=probe.player.entryIds.map(i=>i+10000)')
                page.wait_for_timeout(100)
                assert box.evaluate('e=>e.scrollTop')==0
                assert not page.evaluate('probe.commands')
            assert not media and not errors
            return
        if kind=='end':
            # Visit the whole scroll path with overlapping viewports. Do not mix this elapsed
            # time with the 10 s fixed-distance series. Near-end may append another batch.
            reached=box.evaluate("""async (e,n)=>{const start=performance.now();for(let i=0;i<600;i++){
                e.scrollTop+=Math.max(1,Math.floor(e.clientHeight*.8));
                await new Promise(requestAnimationFrame);await new Promise(requestAnimationFrame);
                if(!e.querySelector('.more')&&e.scrollTop+e.clientHeight>=e.scrollHeight-2){
                    const rows=e.querySelectorAll('.row-slot')
                    if(!e.textContent.includes('Трек '+(n-1)))throw Error('missing last track')
                    return {steps:i+1,rows:rows.length,top:e.scrollTop,elapsed_ms:Math.round(performance.now()-start)}
                }
            }throw Error('end not reached')}""",n)
            assert not media and not errors and not page.evaluate('probe.commands')
            print(json.dumps(dict(scene=scene,variant=variant,mode='to-end',n=n,**reached)),flush=True);return
        cdp=page.context.new_cdp_session(page)
        cdp.send('Performance.enable');host=b.new_browser_cdp_session()
        def metrics():
            m={x['name']:x['value'] for x in cdp.send('Performance.getMetrics')['metrics']}
            return {k:m[k] for k in ('LayoutCount','LayoutDuration','TaskDuration','RecalcStyleDuration','JSHeapUsedSize')}
        before=system(host);m0=metrics()
        result=box.evaluate("""async e=>{
          const frames=[],jobs=[],adds=[],start=performance.now(),size=()=>document.querySelectorAll('*').length;
          const nodes0=size(), rows=()=>e.querySelectorAll('.row-slot').length, rows0=rows();
          const obs=new PerformanceObserver(l=>l.getEntries().forEach(x=>jobs.push(x.startTime)));
          obs.observe({type:'longtask'});const mo=new MutationObserver(()=>adds.push(performance.now()));
          if(e.querySelector('.rows'))mo.observe(e.querySelector('.rows'),{childList:true});
          let prev=start,step=0,r;await new Promise(done=>{function tick(t){
            if(t>=start){frames.push(t-prev);prev=t;}
            const ideal=Math.min(72,1+Math.floor((performance.now()-start)/140));
            if(ideal>step){step=ideal;e.scrollTop=300*step;}
            if(performance.now()-start>=10000){done();return;} r=requestAnimationFrame(tick);
          }r=requestAnimationFrame(tick)});const duration=performance.now()-start;
          jobs.push(...obs.takeRecords().map(x=>x.startTime));obs.disconnect();mo.disconnect();
          const vs=frames.slice(1).sort((a,b)=>a-b),qt=p=>vs[Math.ceil(vs.length*p)-1];
          return {elapsed_ms:Math.round(duration),raf_p50:qt(.5),raf_p95:qt(.95),raf_max:qt(1),
            long_tasks:jobs.length,near_add:jobs.filter(j=>adds.some(a=>Math.abs(a-j)<=100)).length,
            nodes0,nodes1:size(),rows0,rows1:rows(),top:e.scrollTop,height:e.clientHeight,width:e.clientWidth,steps:step}
        }""")
        m1=metrics();after=system(host)
        print(json.dumps(dict(trial=trial,scene=scene,variant=variant,n=n,chromium=b.version,**result,
             before=before,after=after,cpu_s=round(after['cpu']-before['cpu'],4),
             metrics_delta={k:round(m1[k]-m0[k],4) for k in m0})),flush=True)
        assert result['top']==21600, (scene,result['top'])
        assert not errors and not media and not page.evaluate('probe.commands'), errors
    finally:b.close()
with sync_playwright() as pw:
    if args.functional:
        for scene in ['queue','full','player']: run(pw,scene,1,'functional')
    versions=[(base,'after'),(args.compare.rstrip('/'),'before')] if args.compare else [(base,'current')]
    if args.bench:
        for i in range(1,args.trials+1):
            for j,scene in enumerate(args.scene or ['queue','lyrics','library','long']):
                for origin,variant in (versions[::-1] if (i+j)%2 else versions):
                    run(pw,scene,i,'bench',origin,variant)
    if args.end:
        for origin,variant in versions: run(pw,'long',1,'end',origin,variant)
