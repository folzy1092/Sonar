"""N05. Три записи, намеренный повтор и отдельная часть, без записи в медиатеку."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport=dict(width=1280,height=720),reduced_motion='reduce')
    page.set_default_timeout(9000)
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/','data:','blob:')) else r.abort())
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    run=page.evaluate
    button=lambda name:page.get_by_role('button',name=name,exact=True)
    try:
        page.goto(base+'/tests/studio/layers.html',wait_until='commit')
        page.wait_for_function('window.layers && window.fixture?.settings.loaded',timeout=90000)
        run("""() => {
          studio.setup()
          layers.account.checked=true
          fixture.settings.verifiedProfileStamp=()=> 'fixture'
          window.original=fixture.player.tracks.slice(0,4).map((track,i)=>({...track,item_id:'item'+i,
            title:['Берег','Берег (Remix)','Берег - Live','Берег 2'][i], artist:'Север'}))
          window.log=[]
          fixture.api.favorites=async()=>original
          fixture.api.findDuplicates=async()=>[]
          for(const name of ['recordPlay','removeDuplicates','setLike']) fixture.api[name]=async()=>log.push(name)
          studio.router.go('dupes','favorites')
        }""")
        page.get_by_text('Дублей нет',exact=True).wait_for()
        page.screenshot(path=out/'duplicates.png',animations='disabled')
        button('Версии песен').click()
        expect(button('Это разные песни')).to_have_count(2)
        page.screenshot(path=out/'editions.png',animations='disabled')
        button('Это разные песни').first.click()
        expect(button('Это разные песни')).to_have_count(1)
        button('Дубли').click()
        button('Версии песен').click()
        expect(button('Это разные песни')).to_have_count(1)
        page.get_by_text('Разъединённые версии',exact=True).click()
        button('Вернуть в группу').click()
        expect(button('Это разные песни')).to_have_count(2)
        assert run('log')==[]
        assert not errors,errors
        print('N05 разъединение → повторный вход → возврат обеих версий без записи лайков и истории')
    finally:
        print(errors)
        browser.close()
