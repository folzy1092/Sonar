"""Production Home via Vite; synthetic artwork/audio only, no user media or account."""
import os
from playwright.sync_api import expect, sync_playwright

BASE = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5187').rstrip('/')
DIMS = [(1297, 850, 1), (1024, 720, 1.25), (760, 660, 1)]

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=[
        '--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage', '--autoplay-policy=no-user-gesture-required'])
    for width, height, zoom in DIMS:
        p = browser.new_page(viewport={'width': width, 'height': height}, locale='ru-RU', reduced_motion='no-preference')
        p.set_default_timeout(12000)
        failures = []
        p.on('pageerror', lambda e: failures.append(str(e)))
        p.route('https://**', lambda r: r.abort())
        p.goto(BASE + '/tests/home-player-polish/fixture.html')
        p.locator('.hero .listen').wait_for()
        p.evaluate("""async zoom => {
          const [{settings}, {mixes}, {wave}, {player}, {WAVE_FILTER_EMPTY}, {t}, {setAnimations}] = await Promise.all([
            import('/src/lib/settings.svelte.ts'), import('/src/pages/mixes.svelte.ts'),
            import('/src/player/my-wave.svelte.ts'), import('/src/player/player.svelte.ts'),
            import('/src/lib/wave-controls.ts'), import('/src/lib/i18n.svelte.ts'), import('/src/lib/motion.ts')])
          polish('dark', 'crimson', zoom);
          settings.set('appearance.animations', true)
          setAnimations(true)
          settings.set('profile.name', 'Проверка длинного имени')
          settings.set('tabs.pins', [{ref:'liked', title:'Любимые', cover:null}])
          settings.set('wave.track_language','en')
          settings.set('wave.genre','rap')
          wave.error = t(WAVE_FILTER_EMPTY)
          const art = ['#ea6d39','#7a8ef3','#98d84c','#d56dab'].map((color, i) => {
            const c=document.createElement('canvas'); c.width=112+i*46; c.height=240-i*35
            const ctx=c.getContext('2d'); ctx.fillStyle=color; ctx.fillRect(0,0,c.width,c.height)
            return c.toDataURL('image/png')
          })
          mixes.capsule = art.map((cover_url,i) => ({...player.current, ref:'sc:'+ (611+i), cover_url,
            artist:'Artist '+i, artists:[{name:'Artist '+i}], album:{ref:'sc:album:'+(911+i)}}))
          const canvas = () => document.querySelector('.hero canvas')
          const ctx = new AudioContext()
          const gen = ctx.createOscillator(), gain = ctx.createGain(), sink = ctx.createGain(), analyser = ctx.createAnalyser()
          gen.frequency.value = 100; analyser.fftSize=2048; analyser.smoothingTimeConstant=.65
          gain.gain.value=0; sink.gain.value=0
          gen.connect(gain); gain.connect(analyser); analyser.connect(sink); sink.connect(ctx.destination)
          gen.start(); await ctx.resume(); player.analyser=analyser; player.playing=true
          const sample=document.createElement('canvas'); sample.width=96; sample.height=48
          const capture=sample.getContext('2d',{willReadFrequently:true})
          let retries = 0
          window.heroArt = {
            shortage: cause => {
              wave.error = null
              wave.shortage = cause
              wave.retryShortage = async () => { retries++; wave.shortage = null }
            },
            retries: () => retries,
            tone: on => gain.gain.setTargetAtTime(on?.75:0, ctx.currentTime, .02),
            filters: () => [settings.get('wave.track_language'), settings.get('wave.genre')],
            frame: () => {
              const c=canvas(); capture.clearRect(0,0,sample.width,sample.height)
              capture.drawImage(c,0,0,sample.width,sample.height)
              const d=capture.getImageData(0,0,sample.width,sample.height).data
              let lit=0, hash=0
              for(let i=3;i<d.length;i+=4){lit+=d[i]>30; hash=(hash*33+d[i])|0}
              return [lit,hash,c.width,c.height]
            }
          }
        }""", zoom)
        hero = p.locator('.hero')
        status = hero.get_by_role('status')
        pins = p.locator('.pins')
        expect(status).to_contain_text('Мало совпадений')
        assert hero.evaluate("e => getComputedStyle(e).backgroundColor") == 'rgba(0, 0, 0, 0)'
        assert status.bounding_box()['y'] + status.bounding_box()['height'] < pins.bounding_box()['y']
        assert hero.locator('.filter-notice').evaluate("e => getComputedStyle(e).position") == 'static'
        reset = hero.get_by_role('button', name='Сбросить фильтры')
        reset.focus()
        reset.press('Enter')
        expect(status).to_have_count(0)
        expect(hero.locator('.listen')).to_be_focused()
        assert p.evaluate('heroArt.filters()') == ['any', 'any']

        p.evaluate("heroArt.shortage('matches')")
        expect(status).to_contain_text('Мало совпадений')
        expect(reset).to_have_count(0)  # No misleading reset if filters are already unrestricted.
        p.evaluate("heroArt.shortage('provider')")
        expect(status).to_contain_text('Не удалось проверить все источники Sonar Mix')
        expect(reset).to_have_count(0)
        hero.get_by_role('button', name='Повторить', exact=True).press('Enter')
        expect(status).to_have_count(0)
        assert p.evaluate('heroArt.retries()') == 1
        expect(hero.locator('.listen')).to_be_focused()

        collage = p.locator('.mix .art:has(.grid)').first
        expect(collage.locator('.grid img')).to_have_count(4)
        collage.scroll_into_view_if_needed()
        p.wait_for_function("[...document.querySelectorAll('.mix .grid img')].every(i=>i.complete && i.naturalWidth)")
        geom = collage.evaluate("""e => {
          const grid=e.querySelector('.grid'), img=[...grid.querySelectorAll('img')].map(e=>e.getBoundingClientRect())
          const g=grid.getBoundingClientRect(), a=e.getBoundingClientRect()
          if (Math.abs(a.width-g.width)>.5 || Math.abs(a.height-g.height)>.5 || Math.abs(a.y-g.y)>.5) return {cover:false, a:[a.y,a.width,a.height], g:[g.y,g.width,g.height]}
          return {cover:img.every((r,i)=>{
            const x=g.left+(i%2)*g.width/2, y=g.top+Math.floor(i/2)*g.height/2
            return Math.abs(x-r.left)<.55 && Math.abs(y-r.top)<.55 &&
              Math.abs(r.width-g.width/2)<.55 && Math.abs(r.height-g.height/2)<.55
          }), gap:getComputedStyle(grid).gap, overflow:getComputedStyle(e).overflow}
        }""")
        assert geom['cover'] and geom['gap'] in ('normal','0px') and geom['overflow'] == 'hidden', geom
        collage.hover()
        p.wait_for_function("getComputedStyle(document.querySelector('.mix .art:has(.grid)')).transform !== 'none'")
        assert collage.locator('img').evaluate_all("imgs => imgs.every(i=>getComputedStyle(i).transform==='none' && getComputedStyle(i).objectFit==='cover')")
        p.emulate_media(reduced_motion='reduce')
        p.wait_for_function("getComputedStyle(document.querySelector('.mix .art:has(.grid)')).transform === 'none'")
        p.locator('#home').evaluate('el => el.scrollTop=0')
        p.mouse.move(1,1)
        p.wait_for_function('heroArt.frame()[0] > 20')
        p.wait_for_timeout(175)  # Allow the 15 fps calm canvas to settle after toggling OS motion.
        still = p.evaluate('heroArt.frame()')
        p.evaluate('heroArt.tone(true)')
        p.wait_for_timeout(330)
        assert p.evaluate('heroArt.frame()') == still, 'Reduce Motion drew sound motion'

        if width == DIMS[0][0]:
            p.evaluate('heroArt.tone(false)')
            p.emulate_media(reduced_motion='no-preference')
            p.wait_for_timeout(350)
            idle_box = hero.locator('canvas').bounding_box()
            quiet = p.evaluate('heroArt.frame()')
            p.evaluate('heroArt.tone(true)')
            p.wait_for_function('(minimum) => heroArt.frame()[0] > minimum', arg=quiet[0]*1.12)
            assert hero.locator('canvas').bounding_box() == idle_box, 'audio changed Home layout'
            p.evaluate("document.documentElement.classList.add('idle')")
            p.wait_for_timeout(110)
            frozen = p.evaluate('heroArt.frame()')
            p.wait_for_timeout(200)
            assert p.evaluate('heroArt.frame()') == frozen
        assert not failures, failures
        print(f'PASS Home {width}×{height} at {zoom*100:g}%: transparent hero, inline status/reset, gapless collage & motion', flush=True)
        p.close()
    browser.close()
