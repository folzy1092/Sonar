"""T07. Настройки и настоящие события графа, синтетические устройства."""
from pathlib import Path
import os
import sys
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),
        args=['--mute-audio', '--autoplay-policy=no-user-gesture-required'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(15000)
    errors = []
    page.on('pageerror', lambda e: errors.append(e.stack))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    page.add_init_script("""
      window.route=''; window.onlinePhones=true
      Object.defineProperty(AudioContext.prototype,'sinkId',{get:()=>route})
      AudioContext.prototype.setSinkId=async function(id){
        if(id==='denied') throw Error('test')
        route=id; this.dispatchEvent(new Event('sinkchange'))
      }
      navigator.mediaDevices.enumerateDevices=async()=>[
        {kind:'audiooutput',label:'System',deviceId:'default',groupId:'sys'},
        {kind:'audiooutput',label:'B',deviceId:'denied',groupId:'b'},
        ...(onlinePhones?[{kind:'audiooutput',label:'Headphones',deviceId:'phones',groupId:'a'}]:[])
      ]
      navigator.mediaDevices.getUserMedia=async()=>{throw Error('unexpected')}
    """)
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("() => {studio.setup(); listFixture.settingsPanel.show('player','audio')}")
    headphones=page.get_by_role('radio',name='Headphones')
    headphones.click()
    page.wait_for_function("fixture.settings.get('audio.output_device')==='phones'")
    page.get_by_role('radio',name='B Устройство',exact=False).first.click()
    page.get_by_text('Не удалось сменить устройство вывода',exact=True).wait_for()
    assert headphones.get_attribute('aria-checked')=='true'
    assert run("fixture.settings.get('audio.output_device')")== 'phones'
    run("""() => {
      fixture.music.length=0
      fixture.player.playing=true
      listFixture.settingsPanel.open=false
      onlinePhones=false
      navigator.mediaDevices.dispatchEvent(new Event('devicechange'))
    }""")
    page.wait_for_function("!fixture.player.playing && fixture.player.output.issue==='lost'")
    run("listFixture.settingsPanel.show('player','audio')")
    page.get_by_text('Аудиовыход изменился. Проверь громкость перед воспроизведением.',exact=True).first.wait_for()
    assert run('fixture.music')==['pause'] and not errors,errors
    page.screenshot(path=out/'lost.png')
    browser.close()
    print('PASS confirmed selection, rejected change, loss outside settings, no automatic restart')
