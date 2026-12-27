"""WIN-A10. Локальная карточка, отмена старого ответа и реальная дека с синтетическим WAV."""
import base64
from io import BytesIO
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
import wave
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)


def card(page):
    page.goto(base+'/tests/community-eq/fixture.html?deep',wait_until='commit')
    page.wait_for_function('window.fixture?.settingsPanel',timeout=90000)
    run=page.evaluate
    run("""()=>{
        const {settingsPanel,user,responses}=fixture
        window.answer=(i,name)=>responses[i]({deep:true,via:'seat',owner:{username:name},
          seats:null,balance:0,ends_at:Date.now()+86400000,plan:'echo',payments_enabled:false})
        settingsPanel.show('subscription','plans')
    }""")
    details=page.locator('section.deep')
    page.wait_for_function('fixture.responses.length===1')
    run("answer(0,'first')")
    expect(details).to_contain_text('@first')
    # Сведения о месте сами по себе не дают прав без подтверждённого /me.
    expect(page.locator('section.access')).to_contain_text('Бесплатный Sonar')
    expect(page.locator('section.access')).to_contain_text('Нет оплаченной подписки')
    for surface in ('classic','monolith'):
        run('v=>fixture.settings.set("appearance.surface",v)',surface)
        for mark in (page.locator('.side .i-deep').first,details.locator('.i-deep')):
            expect(mark).to_be_visible()
            assert mark.evaluate("""e=>{
                const box=e.getBoundingClientRect()
                return box.width>=14 && box.width<=24 && box.width===box.height && e.children.length===2 &&
                    [...e.children].every(p=>{const r=p.getBBox();return r.width>0&&r.height>0&&r.x>=0&&r.y>=0&&r.x+r.width<=24&&r.y+r.height<=24})
            }""")
        page.screenshot(path=out/f'{surface}.png')
    run("fixture.user('second')")
    expect(details).to_have_count(0)
    page.wait_for_function('fixture.responses.length===2')
    run("fixture.user('viewer1')")
    page.wait_for_function('fixture.responses.length===3')
    run("answer(2,'final');answer(1,'outdated')")
    expect(details).to_contain_text('@final')
    assert '@outdated' not in details.inner_text()
    assert run("fixture.requests.every(r=>r.method==='GET')")
    run("fixture.settingsPanel.show('player','audio')")
    expect(page.get_by_text('Сведение — только с Sonar Deep.',exact=False)).to_be_visible()
    blend=page.get_by_role("button",name="Сведение",exact=True)
    expect(blend).to_be_disabled()
    blend.scroll_into_view_if_needed()
    expect(page.get_by_text('Сведение — только с Sonar Deep.',exact=False)).to_be_in_viewport()
    page.screenshot(path=out/'reason.png')
    print('PASS icons, effective basis, disabled Blend reason, A/B/A reply')


def quality(page):
    data=BytesIO()
    with wave.open(data,'wb') as stream:
        stream.setparams((1,2,8000,0,'NONE',''))
        stream.writeframes(bytes(8000*2*75))
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media',timeout=90000)
    page.evaluate("""async wav=>{
        const {api,settings:s,player:p}=fixture
        for (const key of ['play','pause','seek','toggle']) delete p[key]
        studio.updater.auto=async()=>{}
        studio.router.go('player')
        s.set('audio.mse',false)
        s.set('appearance.animations',false)
        s.set('audio.blend',false)
        s.set('general.similar_autoplay',false)
        const blob=new Blob([Uint8Array.from(atob(wav),v=>v.charCodeAt(0))],{type:'audio/wav'})
        const url=URL.createObjectURL(blob)
        Object.assign(window,{p,url})
        api.cacheTracks=api.mediaUpdate=api.recentKeep=async()=>{}
        api.trackSound=async()=>null
        api.preferredTwins=async()=>[]
        api.streamUrl=async ref=>({kind:'file',quality:'WAV',url,
            via:{from:'sp',ref:'ym:22',service:'ym',reason:'premium'},source:null})
        const track={ref:'sp:18',title:'Тестовый трек',artist:'Стенд',artists:[],duration_ms:75000,album:null,
            url:null,cover_url:null,available:true,explicit:false}
        await p.playList([track],0)
    }""",base64.b64encode(data.getvalue()).decode())
    page.wait_for_function("p.playing && p.current.ref==='sp:18' && p.media.currentSrc===url")
    button=page.locator('.quality.press')
    expect(button).to_contain_text('WAV · Яндекс Музыка')
    button.press('Enter')
    dialog=page.locator('dialog.signal')
    expect(dialog).to_contain_text('WAV')
    expect(dialog).to_contain_text('Яндекс Музыка')
    page.screenshot(path=out/'source.png')
    page.keyboard.press('Escape')
    expect(button).to_be_focused()
    print('PASS selected Spotify, served Yandex, format WAV, dialog and focus')


with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio','--autoplay-policy=no-user-gesture-required'])
    for check in (card,quality):
        page=browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
        page.set_default_timeout(12000)
        errors=[]
        page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
        page.on('pageerror',lambda e:errors.append(str(e)))
        try:
            check(page)
            assert not errors,errors
        except Exception:
            page.screenshot(path=out/f'{check.__name__}-fail.png')
            print(errors)
            raise
        finally:
            page.close()
    browser.close()
