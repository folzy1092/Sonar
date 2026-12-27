"""T05. Настоящие очередь и окно подтверждения, синтетические приглашение и ответы Проводника."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda err: errors.append(str(err)))

    def route(r):
        if not r.request.url.startswith((base+'/', 'data:', 'blob:')):
            return r.abort()
        if r.request.resource_type == 'script' and urlsplit(r.request.url).path == '/src/components/QueueTools.svelte' and 'type=style' not in r.request.url:
            response = r.fetch()
            desktop = 'import { isTauri } from "/src/lib/tauri.ts";'
            if desktop not in response.text():
                errors.append('Не найден признак запуска в приложении')
                return r.fulfill(response=response)
            return r.fulfill(response=response, body=response.text().replace(desktop, 'const isTauri=true;'))
        return r.continue_()

    page.route('**/*', route)
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=60000)
    run = page.evaluate
    run("""async () => {
        const files = await import('/src/player/queue-files.ts')
        studio.setup()
        const { player:p, api, settings } = fixture
        settings.verifiedProfileStamp = () => 'test'
        p.context='queue'
        p.entryIds=p.tracks.map((_,i)=>i+100)
        p.autoIndices=new Set()
        p.manualIndices=new Set()
        const refs=['local:a','local:b']
        const tracks=refs.map(ref=>({...p.tracks[0],ref,title:'Север',available:true}))
        p.tracks=[...tracks,...p.tracks.slice(2)]
        api.cacheTracks=async()=>{}
        api.offlineRefs=async()=>refs
        window.calls=[]
        window.drop=id=>{void files.reviewFiles(id)}
        window.__TAURI_INTERNALS__={invoke:async(command,args)=>{
            calls.push([command,args])
            const names=['Север.wav · Сцена','Север.wav · Ремиксы']
            if(command==='queue_drop_preview')return {
                id:args.id,names:args.id===1?Array.from({length:256},(_,i)=>names[0]+' '+i):names,
                skipped:4,truncated:args.id===1,folder:null
            }
            if(command==='queue_copy_preview')return {
                id:3,names:['Север.wav → Север (2).wav'],folder:'Тест',skipped:0,truncated:false
            }
            if(command==='queue_files_accept')return args.id===3?{tracks:[],copied:1}:{tracks,copied:0}
            if(command!=='queue_files_cancel')throw Error(command)
        }}
        studio.queue()
        window.before={count:p.order.length,current:p.current.ref,position:p.positionMs,music:fixture.music.slice()}
    }""")
    dialog = page.get_by_role('alertdialog')
    files = dialog.locator('.files')
    run('drop(1)')
    expect(dialog).to_contain_text('Пропущено: 4')
    expect(files.locator('div')).to_have_count(256)
    files.focus()
    page.keyboard.press('End')
    page.wait_for_function("() => {const e=document.querySelector('.files');return e.scrollTop+e.clientHeight>=e.scrollHeight-1}")
    page.screenshot(path=out/'preview.png')
    page.keyboard.press('Escape')
    expect(dialog).to_have_count(0)
    assert run("calls.at(-1)[0]==='queue_files_cancel' && fixture.player.order.length===before.count")
    run('drop(2)')
    expect(files.locator('div')).to_have_count(2)
    dialog.get_by_role('button', name='В очередь', exact=True).click()
    expect(dialog).to_have_count(0)
    assert run("""() => {
        const p=fixture.player
        return p.order.length===before.count+2 && p.current.ref===before.current &&
          p.positionMs===before.position && p.order.slice(-2).map(i=>p.tracks[i].ref).join()==='local:a,local:b' &&
          fixture.music.length===before.music.length
    }""")
    pane = page.locator('.pane')
    button = lambda label: pane.get_by_role('button', name=label, exact=True)
    button('Скопировать файлы').click()
    expect(dialog).to_contain_text('Север (2).wav')
    expect(dialog).to_contain_text('«Тест»')
    page.screenshot(path=out/'copy.png')
    dialog.get_by_role('button', name='Скопировать файлы', exact=True).click()
    expect(dialog).to_have_count(0)
    assert run("calls.at(-1)[0]==='queue_files_accept' && calls.at(-1)[1].id===3")
    button('Выбрать треки').click()
    pane.locator('[data-queue-entry="101"] .row.queue').click()
    expect(button('Скопировать файлы')).to_be_enabled()
    pane.locator('[data-queue-entry="102"] .row.queue').click()
    expect(button('Только локальные файлы')).to_be_disabled()
    pane.screenshot(path=out/'selection.png')
    assert not errors, errors
    print('T05 · 256 строк, клавиатура, отмена, две копии, без перезапуска, имя копии и смешанный выбор прошли')
    browser.close()
