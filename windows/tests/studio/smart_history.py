"""N02, N03. Редактор правил в приложении. Вычисление истории проверяют тесты Rust."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base + '/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""async () => {
      studio.setup(true)
      const {api,smartLists,blankRules}=listFixture
      window.historyTest={smartLists}
      api.smartPreview=async rules=>{
        historyTest.last=rules
        if (rules.v===2) return {track_count:2,duration_ms:200000,covers:[],
          tracks:fixture.player.tracks.slice(0,2),reasons:[[1,3],[2,3]],error:null}
        return {track_count:0,duration_ms:0,covers:[],tracks:[],error:null}
      }
      api.createSmartPlaylist=async(name,rules)=>{
        historyTest.entry={id:'sm_a',name,rules,tracks:[],track_count:0,duration_ms:0,covers:[],error:null}
        return historyTest.entry
      }
      api.smartPlaylists=async()=>[historyTest.entry]
      api.smartPlaylist=async()=>historyTest.entry
      smartLists.edit({id:null,name:'',rules:blankRules()})
    }""")
    def choose(name,field):
        page.get_by_role('button',name=name,exact=True).click()
        page.wait_for_function("id=>historyTest.last?.conditions?.at(-1)?.field===id",arg=field)
    choose('Давно не слушал','last_played')
    assert run('historyTest.last.conditions.map(c=>c.field)')==['plays','last_played']
    choose('Добавил, но не слушал','plays')
    assert run('historyTest.last.conditions[0].value')==0
    choose('Только без пропусков','no_skips')
    assert run('historyTest.last.source.kind')=='played'
    page.screenshot(path=out/'no-skips.png')
    page.get_by_role('button',name='Создать',exact=True).click()
    page.wait_for_function('Boolean(historyTest.entry)')
    run('historyTest.smartLists.editExisting(historyTest.entry)')
    page.get_by_text('Хотя бы одно прослушивание',exact=False).wait_for()
    assert run('historyTest.smartLists.draft.rules.conditions')==[{'field':'no_skips'}]
    run("""() => {
      historyTest.smartLists.edit({id:null,name:'Проверка групп',rules:{...listFixture.blankRules(),match:'all',
        conditions:[{field:'service',op:'is',value:'sc'},{field:'service',op:'is',value:'ym'},{field:'plays',op:'gte',value:1}]}})
    }""")
    page.get_by_role('button',name='Связь с предыдущим условием').first.click()
    page.get_by_text('ИЛИ в группе',exact=True).last.click()
    page.get_by_role('button',name='НЕ',exact=True).last.click()
    page.wait_for_function("historyTest.last.logic?.join(',')==='1,2,-1'")
    page.get_by_text('Совпали условия 1, 3').scroll_into_view_if_needed()
    page.get_by_text('Совпали условия 2, 3').scroll_into_view_if_needed()
    page.screenshot(path=out/'examples.png')
    page.get_by_text('Условие 1',exact=True).scroll_into_view_if_needed()
    page.screenshot(path=out/'groups.png')
    page.get_by_role('button',name='Создать',exact=True).click()
    page.wait_for_function('historyTest.entry.rules.v===2')
    run('historyTest.smartLists.editExisting(historyTest.entry)')
    assert run('historyTest.smartLists.draft.rules.logic')==[1,2,-1]
    assert not errors, errors
    browser.close()
    print('N02 N03 OK')
