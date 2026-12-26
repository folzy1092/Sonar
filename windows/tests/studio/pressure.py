"""Z02. Реальный офлайн-поиск и прокрутка в Helium, синтетические ответы без Tauri."""
import json
import math
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

here = Path(__file__).resolve().parent
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
if urlsplit(base).hostname != '127.0.0.1':
    raise ValueError('Нужен локальный стенд')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
samples = int(os.environ.get('SONAR_PRESSURE_RUNS', '7'))
sizes = [100, 10000, 100000]

def percentile(values, q):
    return round(sorted(values)[math.ceil(q * len(values)) - 1], 2)


def check(page, size):
    page.goto(base + '/tests/studio/search.html?offline')
    page.wait_for_function('window.audit?.useLibrary !== undefined')
    page.evaluate("""async size => {
      const {rows}=await import('/stress-library.mjs')
      const icons = Array.from({length:10}, (_,i) => 'data:image/svg+xml,'+encodeURIComponent(
        '<svg xmlns="http://www.w3.org/2000/svg" width="48" height="48"><rect width="48" height="48" fill="hsl('+(i*36)+' 60% 35%)"/></svg>'))
      window.metrics={pool:0, local:0, heap:[], long:[], start:[], scroll:[], query:[], render:[], covers:[]}
      window.frame=()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))
      window.heap=()=>metrics.heap.push(performance.memory.usedJSHeapSize)
      new PerformanceObserver(l=>metrics.long.push(...l.getEntries().map(x=>x.duration)))
        .observe({type:'longtask'})
      window.reset=async seed=>{
        const start=performance.now()
        window.tracks=Array.from(rows(size,seed), ({track},i)=>({...track, cover_url:icons[i%5]}))
        audit.useLibrary(tracks,metrics)
        await frame()
        metrics.start.push(performance.now()-start)
        heap()
      }
      window.run=async (i)=>{
        const once=async q=>{
          const start=performance.now()
          const n=metrics.pool
          audit.setQuery(q)
          const presented=()=>document.querySelector('.list [data-search-key]')
          while (n===metrics.pool || !presented()) {
            if(performance.now()-start>15000) throw Error('no results: '+q)
            await new Promise(requestAnimationFrame)
          }
          await frame()
          heap()
          return performance.now()-start
        }
        metrics.query.push(await once(i%2?'о':'е'))
        const box=document.querySelector('.scroll')
        const start=performance.now()
        box.scrollTop=box.scrollHeight
        await frame()
        if(!box.scrollTop) throw Error('no scrolling')
        box.scrollTop=0
        await frame()
        metrics.scroll.push(performance.now()-start)
        heap()
        const before=document.querySelector('.list .row img')?.src
        const n=performance.now()
        const icon=icons[5+i%5]
        for(const row of tracks) row.cover_url=icon
        metrics.render.push(performance.now()-n)
        const cost=await once(i%2?'о ':'е ')
        const img=document.querySelector('.list .row img')
        if(!img || img.src===before || img.src!==icon) throw Error('stale cover')
        await img.decode()
        metrics.covers.push(cost)
        heap()
      }
    }""", size)
    for i in range(samples):
        page.evaluate('(i)=>reset(1200+i)', i)
        page.evaluate('(i)=>run(i)', i)
    data = page.evaluate('({...metrics,providers:audit.read.length})')
    assert data['providers'] == 0 and data['pool'] == samples*2, data['pool']
    summary = {k:[percentile(data[k],.5),percentile(data[k],.95)] for k in ('start','query','scroll','render','covers')}
    summary.update(heapMiB=round(max(data['heap'])/1048576,1), longestTask=max(data['long'],default=0),
                   local=data['local'], pool=data['pool'], providers=data['providers'])
    print(size, json.dumps(summary))
    return {'summary':summary,'samples':data}


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio','--enable-precise-memory-info'])
    result = {}
    for size in sizes:
        page = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
        errors = []
        page.on('pageerror',lambda e: errors.append(str(e)))
        page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
        page.route(base+'/stress-library.mjs',lambda r: r.fulfill(path=here.parents[2]/'shared/studio/library.mjs',content_type='text/javascript'))
        result[size] = check(page, size)
        assert not errors, errors
        page.close()
        (out/'pressure.json').write_text(json.dumps(result,indent=2))
    browser.close()
