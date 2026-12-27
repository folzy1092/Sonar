"""Z04. Смена владельца, экрана и подписок в настоящем App. Только локальный профиль."""
import json
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.add_init_script("""{
      const live = new Map(), add = window.setInterval, cancel = window.clearInterval
      window.setInterval = (fn, delay, ...args) => {
        const id = add(fn, delay, ...args)
        live.set(id, [delay, new Error().stack.split('\\n')[2]])
        return id
      }
      window.clearInterval = id => { live.delete(id); cancel(id) }
      window.intervals = () => Array.from(live.values())
    }""")
    dev = page.context.new_cdp_session(page)
    dev.send('Performance.enable')
    page.goto(base+'/tests/studio/layers.html',wait_until='commit')
    page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
    page.evaluate("""() => {
      if (window.__TAURI_INTERNALS__) throw new Error('fixture only')
      studio.setup()
      const {account} = studio
      window.cycle = async n => {
        const flush = () => new Promise(ok => requestAnimationFrame(()=>requestAnimationFrame(ok)))
        const settle = async selector => {
          const limit = performance.now() + 4000
          while (document.querySelector(selector)) {
            if (performance.now() > limit) throw Error(selector + ': ' + document.querySelector(selector).outerHTML.slice(0,140))
            await flush()
          }
        }
        account.sessionGeneration++
        account.user = {id:'sample-'+n,username:'reader',display_name:'Reader'}
        account.checked = true
        account.invalidateSession(true)
        await fixture.settings.load()
        fixture.settings.set('appearance.animations',false)
        layers.settingsPanel.show('interface','look')
        await flush()
        layers.playlistMenu.openFav(120,40)
        await flush()
        layers.ask(3)
        await flush()
        if (!document.querySelector('[role=alertdialog]')) throw Error('confirm')
        layers.back()
        await settle('[role=alertdialog]')
        layers.back()
        await settle('[role=menu]:not([inert])')
        layers.settingsPanel.close()
        await flush()
        if (document.querySelector('[role=alertdialog],[role=menu]:not([inert])')) throw Error('layer')
      }
    }""")
    def profile(step):
        dev.send('HeapProfiler.collectGarbage')
        metrics = {x['name']:x['value'] for x in dev.send('Performance.getMetrics')['metrics']}
        sample = {k:int(metrics[k]) for k in ('Nodes','JSHeapUsedSize','JSEventListeners','Documents')}
        sample['intervals'] = page.evaluate('intervals()')
        sample['step'] = step
        print(step, {k:v if k!='intervals' else len(v) for k,v in sample.items()})
        return sample
    page.evaluate('cycle(0)')
    samples = [profile(0)]
    for i in range(1,101):
        page.evaluate('cycle('+str(i)+')')
        if i%20==0:
            samples.append(profile(i))
    (out/'cycles.json').write_text(json.dumps(samples,ensure_ascii=False,indent=2))
    assert not errors,errors[:3]
    previous, last = samples[1], samples[-1]
    assert len(last['intervals']) <= len(previous['intervals'])
    assert last['JSEventListeners'] - previous['JSEventListeners'] < 20
    assert last['Nodes'] - previous['Nodes'] < 200
    assert last['Documents'] <= previous['Documents']
    browser.close()
