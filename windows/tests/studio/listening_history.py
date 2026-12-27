"""S01–04. Календарь на настоящей странице статистики, без личной истории."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

base=os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5392')
out=Path(sys.argv[1])
out.mkdir(exist_ok=True,parents=True)
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),args=['--mute-audio'])
    page=browser.new_page(viewport={'width':1280,'height':720},timezone_id='Europe/Berlin',reduced_motion='reduce')
    errors=[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.route('**/*',lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.set_default_timeout(8000)
    page.goto(base+'/tests/studio/lists.html',wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded',timeout=60000)
    run=page.evaluate
    page.clock.set_fixed_time('2026-03-30T18:00:00Z')
    run("""()=>{
      studio.setup()
      const {api,settingsPanel}=listFixture
      fixture.settings.verifiedProfileStamp=()=> 'local'
      api.stats=async()=>({plays:4,tracks:3,artists:2,streak_days:1,per_day:4,top_tracks:[],more_artists:[],total_ms:236000})
      api.recapPeriods=async()=>({months:[],years:[]})
      window.historyTest={rows:[], saved:[], pages:[]}
      const add=(track,at,ms)=>historyTest.rows.push({id:historyTest.rows.length+1,ref:track.ref,artist:track.artist,title:track.title,
        artists:track.artists.map(a=>a.name),played_at:Date.parse(at),listened_ms:ms})
      const [a,b,c]=fixture.player.tracks
      add(a,'2026-02-28T22:40:00Z',60000)
      add(a,'2026-03-29T22:01:00Z',60000)
      add(b,'2026-03-29T22:01:56Z',60000)
      add(c,'2026-03-29T23:42:00Z',60000)
      api.listeningPage=async (scope,after,through)=>{
        historyTest.pages.push([scope,after,through])
        const {rows}=historyTest
        return {rows:rows.slice(after,after+2),through:rows.length,more:after+2<rows.length}
      }
      api.saveReturns=async(scope,name,refs)=>{
        historyTest.saved.push({scope,name,refs})
        return 'pl_private'
      }
      settingsPanel.show('account','stats')
    }""")
    box=page.locator('.listening')
    def shot(name,locator):
        locator.scroll_into_view_if_needed()
        page.screenshot(path=out/(name+'.png'),animations='disabled')
    expect(box.locator('.session')).to_have_count(2)
    expect(box.locator('.timeline > b')).to_contain_text('2:56')
    expect(box.locator('.overlap')).to_have_count(1)
    expect(box.locator('.returning')).to_have_count(1)
    assert run("historyTest.pages")==[['local',0,None],['local',2,4]]
    shot('day',box.locator('.calendar'))
    shot('periods',box.locator('.periods'))
    box.get_by_text('7 дней',exact=True).click()
    expect(box.locator('.period').first).to_contain_text('За этот период нет прослушиваний')
    box.locator('.save').click()
    expect(box.get_by_text('Личный плейлист создан')).to_be_visible()
    assert run("historyTest.saved[0].refs")==[run('historyTest.rows[0].ref')]
    box.locator('[data-select=listening-zone]').click()
    box.get_by_role('option',name='UTC',exact=True).click()
    expect(box.locator('.timeline')).to_contain_text('За этот день нет прослушиваний')
    box.locator('.days').get_by_text('29',exact=True).click()
    expect(box.locator('.session')).to_have_count(2)
    box.get_by_text('Сбросить',exact=True).click()
    expect(box.locator('.timeline')).to_contain_text('За этот день нет прослушиваний')
    box.get_by_role('button',name='Предыдущий месяц').click()
    expect(box.locator('.days button')).to_have_count(28)
    box.get_by_role('button',name='Следующий месяц').click()
    box.get_by_text('Сбросить',exact=True).click()
    box.locator('[data-select=listening-zone]').click()
    box.get_by_role('option',name='Время устройства').click()
    expect(box.locator('.session')).to_have_count(2)
    for lang,w,h in [('de',1240,720),('uk',1340,1240),('en',1920,1080),('pl',720,720),('es',980,720)]:
        page.set_viewport_size({'width':w,'height':h})
        run("l=>fixture.settings.set('general.language',l)",lang)
        box.locator('.periods').scroll_into_view_if_needed()
        assert box.evaluate("n=>n.scrollWidth<=n.clientWidth+1")
        shot(lang,box.locator('.periods'))
    run("fixture.settings.set('general.language','ru'); historyTest.rows=[]")
    box.get_by_role('button',name='Обновить').first.click()
    expect(box.locator('.timeline')).to_contain_text('За этот день нет прослушиваний')
    expect(box.locator('.save')).to_have_count(0)
    run("listFixture.invalidateImportScope()")
    expect(box.locator('.days')).to_have_count(0)
    assert not errors,errors
    browser.close()
print('S01–04 OK')
