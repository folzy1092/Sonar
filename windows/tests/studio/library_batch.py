"""N04. Предпросмотр и повтор только ошибочных правок, без реальной библиотеки."""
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
          const api=fixture.api
          const tracks=fixture.player.tracks.slice(0,4).map((tr,i)=>({...tr,ref:'sc:'+([1,1,2,3][i]),
            title:['Берег','Берег','Ночь','Поля'][i], artist:'Север',item_id:'key-'+i,available:true}))
          const list={id:'pl_set',name:'Дорога',tracks,track_count:tracks.length,hidden:false,
            duration_ms:600000,owner:null,collaborators:[],covers:[]}
          api.playlist=async()=>JSON.parse(JSON.stringify(list))
          api.playlists=async()=>[{...list,tracks:null}]
          window.log=[]
          window.moods={'sc:1':['run'],'sc:3':['night']}
          window.pinned={}
          window.fail=true
          api.trackMoods=async ref=>moods[ref]??[]
          api.setTrackMoods=async(ref,values)=>{
            log.push(['tag',ref,...values])
            if(ref==='sc:2' && fail) {fail=false;throw Error('fixture')}
            return moods[ref]=values
          }
          api.trackSources=async ref=>({services:ref==='sc:3'?['sc']:['sc','ym'],pinned:pinned[ref]??null})
          api.setTrackSource=async(ref,id)=>{log.push(['pin',ref,id]);pinned[ref]=id}
          fixture.player.sourceChanged=async()=>{}
          window.saved=new Set(['sc:3'])
          api.trackAudioStorage=async ref=>saved.has(ref)?'downloaded':'online'
          api.downloadTracks=async rows=>{for(const tr of rows){saved.add(tr.ref);log.push(['save',tr.ref])};return rows.length}
          api.downloadsRemove=async refs=>{for(const ref of refs){saved.delete(ref);log.push(['drop',ref])}}
          api.diskFree=async()=>100000000000
          studio.router.go('playlist',list.id)
        }""")
        button('Выбрать треки').click()
        button('Выбрать все').click()
        page.screenshot(path=out/'selection.png',animations='disabled')
        edit=button('Изменить выбранные треки')
        edit.click()
        modal=page.locator('dialog.playlist-dialog[open]')
        select=lambda text:modal.get_by_text(text,exact=True).first.click()
        close=lambda:modal.get_by_role('button',name='Закрыть',exact=True).click()
        modal.wait_for()
        page.screenshot(path=out/'choose.png',animations='disabled')
        select('Ночь')
        select('Проверить список')
        expect(modal.get_by_text('К изменению: 2',exact=True)).to_be_visible()
        assert run('log')==[]
        page.screenshot(path=out/'preview.png',animations='disabled')
        select('Применить')
        select('Повторить ошибки')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 0')).to_be_visible()
        assert run('log')==[['tag','sc:1','run','night'],['tag','sc:2','night'],['tag','sc:2','night']],run('log')
        close()
        edit.click()
        select('Играть из')
        select('Яндекс Музыка')
        select('Проверить список')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 1')).to_be_visible()
        assert run('pinned')=={'sc:1':'ym','sc:2':'ym'}
        close()
        edit.click()
        select('Скачать')
        select('Проверить список')
        select('Применить')
        expect(modal.get_by_text('Готово: 2 · Ошибок: 0')).to_be_visible()
        assert run('saved.size')==3
        close()
        edit.click()
        select('Удалить из скачанного')
        select('Проверить список')
        select('Применить')
        assert run('saved.size')==3
        select('Удалить')
        expect(modal.get_by_text('Готово: 3 · Ошибок: 0')).to_be_visible()
        assert run('saved.size')==0
        close()
        edit.click()
        select('Проверить список')
        run('layers.account.sessionGeneration++')
        modal.wait_for(state='hidden')
        assert not errors,errors
        print('N04 · предпросмотр, повторы, частичная ошибка, повтор ошибки, источник, скачивание, удаление, смена сессии')
    finally:
        print(errors)
        if page.locator("dialog[open]").count():print(page.locator("dialog[open]").first.inner_text()[:440])
        browser.close()
