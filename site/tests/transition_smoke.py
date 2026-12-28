"""Owner-supplied MP3: no prefetch, real media clock, scrubbing, replay, failure and local requests."""
import os,re,sys,time
from pathlib import Path
from playwright.sync_api import expect, sync_playwright
from site_languages import HOST,LANGS,ROOT,serve

out=Path(sys.argv[1])
out.mkdir(parents=True,exist_ok=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--mute-audio'])
    for lang in LANGS:
        url=HOST+('/' if lang=='ru' else '/'+lang+'/')
        for js in (False,True):
            page=browser.new_page(java_script_enabled=js,viewport={'width':320,'height':720},reduced_motion='reduce')
            errors,media=[],[]
            page.on('pageerror',lambda e: errors.append(str(e)))
            def route(r):
                if r.request.url.endswith('.mp3'):
                    media.append(r.request.url)
                    payload=(ROOT/'previews'/'sonar-blend-no-one-7-stars.mp3').read_bytes()
                    # Starlette's production StaticFiles supports byte-range reads; route.fulfill(path=...)
                    # alone does not. A 200-only fake origin makes the Chromium media seek range empty.
                    m=re.fullmatch(r'bytes=(\d+)-(\d*)',r.request.headers.get('range',''))
                    headers={'Accept-Ranges':'bytes','Content-Type':'audio/mpeg'}
                    if m:
                        start=int(m[1]); end=min(len(payload)-1,int(m[2]) if m[2] else len(payload)-1)
                        if start>end:return r.fulfill(status=416,headers={'Content-Range':f'bytes */{len(payload)}'})
                        headers['Content-Range']=f'bytes {start}-{end}/{len(payload)}'
                        r.fulfill(status=206,headers=headers,body=payload[start:end+1])
                    else:r.fulfill(status=200,headers=headers,body=payload)
                    return
                serve(r)
            page.route('**/*',route)
            page.goto(url,wait_until='load')
            if js and page.locator('[data-cookie-ok]').is_visible():page.locator('[data-cookie-ok]').click()
            demo=page.locator('[data-transition-demo]')
            expect(demo.get_by_text('no one → 7 stars',exact=True)).to_be_visible()
            expect(demo.locator('output')).to_have_attribute('aria-live','off')
            action=demo.locator('button')
            assert not media
            if not js:
                expect(action).to_be_hidden()
            else:
                bar=demo.locator('input')
                action.press('Enter')
                frame=demo.locator('audio')
                for _ in range(50):
                    if frame.evaluate('a=>a.currentTime>.05'):break
                    time.sleep(.1)
                assert frame.evaluate('a=>a.currentTime>.05 && a.duration>23 && a.duration<24'),(lang,media,frame.evaluate('a=>[a.error?.code,a.readyState,a.currentTime]'))
                expect(demo).to_have_class(re.compile('playing'))
                action.press('Space')
                assert frame.evaluate('a=>a.paused')
                bar.focus()
                bar.press('End')
                expect(demo.locator('output')).to_have_text('0:23 / 0:23')
                expect(demo.locator('[data-now]')).to_have_text('7 stars')
                bar.press('Home')
                expect(demo.locator('output')).to_have_text('0:00 / 0:23')
                expect(demo.locator('[data-now]')).to_have_text('no one')
                # Real decoded media seeks across both sides of the measured title change.
                for seconds,title in ((13.8,'7 stars'),(13.5,'no one')):
                    frame.evaluate('(a,t)=>a.currentTime=t',seconds)
                    expect(demo.locator('[data-now]')).to_have_text(title)
                bar.press('End')
                action.press('Enter')
                expect(demo.locator('[data-now]')).to_have_text('no one')
                assert frame.evaluate('a=>a.currentTime<5')
                page.evaluate("window.dispatchEvent(new Event('pagehide'))")
                assert frame.evaluate('a=>a.paused')
                assert set(media)=={HOST+'/previews/sonar-blend-no-one-7-stars.mp3'}
                for scheme in ('light','dark'):
                    page.emulate_media(color_scheme=scheme)
                    for width in (320,375,390,430,768,1024,1280,1440,1920,2560):
                        page.set_viewport_size({'width':width,'height':800})
                        assert demo.evaluate('e=>e.scrollWidth<=e.clientWidth+1'),(lang,width)
                        if lang=='ru' and width in (375,1280):demo.screenshot(path=out/f'blend-{scheme}-{width}.png',animations='disabled')
            assert not errors,errors
            page.close()
        print(lang,flush=True)
    page=browser.new_page()
    page.route('**/*',serve)
    page.route('**/*.mp3',lambda r:r.fulfill(status=404,body='missing'))
    page.goto(HOST+'/')
    if page.locator('[data-cookie-ok]').is_visible():page.locator('[data-cookie-ok]').click()
    demo=page.locator('[data-transition-demo]')
    demo.locator('button').press('Enter')
    expect(demo.locator('[role=status]')).to_be_visible()
    expect(demo).not_to_have_class(re.compile('playing'))
    browser.close()
