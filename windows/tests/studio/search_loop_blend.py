"""TRIAL19. Два локальных WAV с тишиной и синтетические ответы поиска, текста и хранилища."""
import base64
from io import BytesIO
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
import wave

from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)

wav = BytesIO()
with wave.open(wav, 'wb') as stream:
    stream.setparams((1, 2, 8000, 0, 'NONE', ''))
    stream.writeframes(bytes(2 * 8000 * 122))

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    run = page.evaluate
    try:
        page.goto(base+'/tests/studio/lists.html', wait_until='commit')
        page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media', timeout=90000)
        run("""wav=>{
          const {player:p, api, lyrics:l, settings:s} = fixture
          const rows = ['A','B'].map((letter,i)=>({ref:'sc:'+(90+i),title:'Пара '+letter,artist:'Тест '+letter,
            artists:[],duration_ms:122000,album:null,url:null,cover_url:null,available:true,explicit:false}))
          for (const name of ['play','pause','seek','toggle']) delete p[name]
          studio.account.checked=true
          s.verifiedProfileStamp=()=> 'test'
          s.set('general.similar_autoplay',false)
          s.set('queue.add_following',true)
          s.set('audio.mse',false)
          s.set('audio.blend',true)
          s.set('audio.blend_type','auto')
          s.set('appearance.animations',false)
          l.view='both'
          p.snapAccount=p.accountKey()
          p.snapScope='test'
          const blob=new Blob([Uint8Array.from(atob(wav),ch=>ch.charCodeAt(0))],{type:'audio/wav'})
          const urls=rows.map(()=>URL.createObjectURL(blob))
          const records=[], jumps=[], seeks=[], phases=[]
          const seek=p.seek.bind(p)
          p.seek=ms=>{jumps.push([ms,!!p.lyricLoop]);return seek(ms)}
          p.media.addEventListener('seeked',()=>seeks.push(p.media.currentTime))
          window.trial={p, l, urls, records, jumps, seeks, phases, first:p.media}
          setInterval(()=>{if(phases.at(-1)!==p.blend.phase)phases.push(p.blend.phase)},100)
          api.streamUrl=async ref=>({kind:'file',url:urls[rows.findIndex(t=>t.ref===ref)],quality:'wav',via:null,source:null})
          api.search=async()=>rows
          api.searchMore=async()=>({tracks:rows,artists:[],albums:[],playlists:[]})
          api.localTracks=api.localSearch=async()=>[]
          api.preferredTwins=async()=>[]
          api.trackSound=async()=>null
          api.cacheTracks=api.mediaUpdate=api.recentKeep=async()=>{}
          api.lyrics=async track=>({revision:1,lyrics:{source:'sonar',isSynced:true,
            lines:Array.from({length:61},(_,i)=>({time:i*2,duration:2,text:track.title+' · '+i,isBackground:false}))}})
          // Сама подготовка, стык, часы и передача управления идут через настоящий Blend.
          const fill=n=>Array(64).fill(n)
          p.blendAnalysisOf=ref=>({ref,version:3,durationMs:122000,startMs:0,endMs:120000,bpm:128,bpmConf:.9,
            beatMs:468.75,firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,loudness:-10,
            bars:{energy:fill(.5),low:fill(.5),mid:fill(.3),onsets:fill(.5)},
            phrases:['intro','body','drop','outro'].map((kind,i)=>({bar:16*i,kind}))})
          api.recordPlay=async (row,owner,scope)=>{
            if(!Number.isSafeInteger(row.played_at) || !Number.isSafeInteger(row.listened_ms))throw Error('integer Play expected')
            if(owner!==p.accountKey() || scope!=='test')throw Error('wrong scope')
            records.push({...row,title:rows.find(t=>t.ref===row.ref).title,artists:[row.artist],id:records.length+1})
          }
          api.listeningPage=async(scope,after)=>({rows:records.slice(after),through:records.length,more:false})
          api.stats=async()=>({plays:records.length,tracks:records.length,artists:records.length,
            streak_days:1,per_day:records.length,top_tracks:[],more_artists:[],total_ms:records.reduce((n,r)=>n+r.listened_ms,0)})
          api.recapPeriods=async()=>({months:[],years:[]})
          studio.router.go('search')
        }""", base64.b64encode(wav.getvalue()).decode())
        page.locator('.bar .field input:visible').first.fill('Пара')
        page.locator('[data-search-key="track:sc:90"]').first.click()
        page.wait_for_function('trial.p.playing && trial.p.order.length===2')
        page.get_by_role('button', name='Полноэкранный плеер', exact=True).first.click()
        full = page.locator('.fs .lyrics')
        line = lambda i: full.locator(f'[data-line="{i}"]')
        button = lambda name: full.locator('.reading-tools').get_by_role('button', name=name, exact=True)
        line(31).click()
        page.wait_for_function('trial.p.media.currentTime>=62')
        page.locator('.g-btn.more').first.click()
        page.get_by_role('menuitem', name='Закладки трека', exact=True).click()
        dialog = page.locator('dialog.bookmarks')
        dialog.get_by_role('textbox').fill('Отметка A')
        dialog.get_by_role('button', name='Добавить закладку', exact=True).click()
        expect(dialog.get_by_text('Отметка A', exact=True)).to_be_visible()
        page.keyboard.press('Escape')
        button('Повтор фрагмента').click()
        line(32).click()
        button('Повторять').click()
        page.wait_for_function('trial.seeks.filter(t=>Math.abs(t-64)<.25).length>=2')
        button('Остановить повтор').click()
        assert run('!trial.p.lyricLoop && trial.jumps.filter(j=>!j[1]).length===1 && trial.jumps[0][0]===62000')
        print('A', run('[trial.jumps,trial.seeks,trial.phases]'))
        page.wait_for_function('trial.p.current.ref==="sc:91" && trial.l.ref==="sc:91" && trial.records.length>0', timeout=75000)
        page.wait_for_function('''()=>{
          const row=document.querySelector('.fs .lyrics .active[data-line]')
          const elapsed=trial.p.media.currentTime-Number(row?.dataset.line)*2
          return row && row.textContent.includes('Пара B') && elapsed>.2 && elapsed<1.7
        }''')
        assert run('trial.phases.includes("running") && trial.p.media!==trial.first && !trial.p.lyricLoop')
        assert run('trial.records.length===1 && trial.records[0].ref==="sc:90" && trial.records[0].context==="search"')
        run('studio.updater.later()')
        print('B', run('[trial.l.ref,trial.p.media.currentTime,trial.phases,trial.records]'))
        page.screenshot(path=out/'b.png')
        run('trial.p.pause(); trial.l.close(); listFixture.settingsPanel.show("account","stats")')
        expect(page.locator('.listening .session')).to_have_count(1)
        expect(page.locator('.listening .session')).to_contain_text('Пара A')
        expect(page.locator('.listening .session')).not_to_contain_text('Пара B')
        page.locator('.listening .session').scroll_into_view_if_needed()
        page.screenshot(path=out/'history.png')
        # Второй трек достигает порога истории своим временем. Заканчиваем
        # очередь обычной командой, без подмены часов или счётчика прослушивания.
        run('listFixture.settingsPanel.close(); trial.p.play()')
        page.wait_for_function('trial.p.listenedMs>=31000', timeout=46000)
        run('trial.p.next()')
        page.wait_for_function('trial.records.length===2')
        assert run("trial.records.every((r,i)=>r.ref==='sc:'+(90+i) && r.context==='search' && r.listened_ms>=30000)")
        assert run('trial.records[1].played_at>trial.records[0].played_at')
        assert not errors, errors
        print('История', run('trial.records'))
    except Exception:
        print('state', run('''()=>{const t=window.trial;if(!t)return null
          const {p,l}=t;return [p.current?.ref,p.order.length,p.error,p.playing,p.media.currentTime,p.accountKey(),
            l.ref,l.status,t.jumps,t.seeks,t.phases,p.blendOn,p.blend.next?.plan?.kind,t.records]}'''), errors)
        page.screenshot(path=out/'failure.png')
        raise
    finally:
        browser.close()
