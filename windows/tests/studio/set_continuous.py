"""TRIAL24. Сет на 45 минут, локальные тестовые тоны и настоящие часы двух деков.
Запускать вручную при изолированном Vite. --smoke проверяет только начало первого перехода.
"""
import argparse
import io
import json
import math
import os
import time
import wave
from array import array
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import sync_playwright

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('out', type=Path)
parser.add_argument('--smoke', action='store_true')
args = parser.parse_args()
args.out.mkdir(exist_ok=True, parents=True)
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'


def signal(index):
    hz = 90 + index * 7
    block = array('h', (int(1400 * math.sin(math.tau * hz * i / 8000)) for i in range(8000)))
    buf = io.BytesIO()
    with wave.open(buf, 'wb') as f:
        f.setparams((1, 2, 8000, 0, 'NONE', ''))
        f.writeframes(block.tobytes() * (300 if index == 16 else 180))
    return buf.getvalue()


def respond(route):
    url = route.request.url
    if url.startswith((base + '/lab-tone?', base + '/preview?')):
        index = int(parse_qs(urlsplit(url).query)['ref'][0].split(':')[1])
        assert 1 <= index <= 40
        return route.fulfill(status=200, content_type='audio/wav', body=signal(index))
    if url.startswith((base + '/', 'blob:', 'data:')):
        return route.continue_()
    route.abort()


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'),
                                 args=['--mute-audio','--autoplay-policy=no-user-gesture-required'])
    page = browser.new_page(viewport=dict(width=1280,height=720), reduced_motion='reduce')
    page.set_default_timeout(90000)
    page.route('**/*', respond)
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    run = page.evaluate
    page.goto(base+'/tests/studio/layers.html', wait_until='commit')
    page.wait_for_function('window.layers && window.fixture?.settings.loaded && fixture.player.media')
    run("""async () => {
      if (window.__TAURI_INTERNALS__) throw Error('fixture only')
      const {settings,api,player:p} = fixture
      await p.pendingQueueRestore
      window.p = p
      window.b = layers.setBuilder
      for (const name of ['play','pause','seek','toggle']) delete p[name]
      for (const [key,value] of Object.entries({'audio.blend':true,'audio.blend_type':'auto',
        'audio.blend_timing':'auto','audio.blend_length':10,'audio.crossfade':6,
        'general.similar_autoplay':false,'general.restore':'none'})) settings.mirror(key,value)
      settings.verifiedProfileStamp = () => 'fixture'
      layers.account.checked = true
      const tracks = Array.from({length:24},(_,i)=>({
        ref:'sc:'+(i+1), item_id:'item-'+(i+1), title:'Тон '+(i+1), artist:'Тест',
        artists:[], duration_ms:i===15 ? 300000 : 180000, available:true, album:null, cover_url:null, url:null, explicit:false
      }))
      const duration = ref => ref === "sc:16" ? 300000 : 180000
      function profile(ref) {
        const fill = v=>Array(duration(ref)/2000).fill(v)
        return {version:3,ref,durationMs:duration(ref),startMs:0,endMs:duration(ref),bpm:120,bpmConf:.97,
          beatMs:500,firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,loudness:-18,
          localLufs:Array(duration(ref)/1000).fill(-18),
          bars:{energy:fill(.5),low:fill(.5),mid:fill(.3),onsets:fill(.5),kicks:fill(0x1111),highAttack:fill(.1)},
          phrases:['intro','body','build','drop','body','outro'].map((kind,i)=>({bar:i*16,kind}))}
      }
      layers.blendAnalysis.request = async ref=>profile(ref)
      layers.blendAnalysis.cancel = ()=>{}
      p.blendAnalysisOf = profile
      const sources = new Map()
      const url = async ref=>{
        if (!sources.has(ref)) {
          const resp = await fetch(location.origin+'/lab-tone?ref='+ref)
          sources.set(ref, URL.createObjectURL(await resp.blob()))
        }
        return sources.get(ref)
      }
      api.streamUrl = async ref=>({url:await url(ref),kind:'file',quality:'PCM',via:null,source:null})
      api.blendSource = async ref=>({url:await url(ref),temp:false})
      api.blendPreviewSource = async ref=>({url:location.origin+'/preview?ref='+encodeURIComponent(ref),temp:false})
      window.rendered = []
      const render = OfflineAudioContext.prototype.startRendering
      OfflineAudioContext.prototype.startRendering = async function(...args) {
        const buffer = await render.apply(this,args)
        rendered.push({ms:buffer.duration*1000,signal:buffer.getChannelData(0).some(x=>Math.abs(x)>.001)})
        return buffer
      }
      api.trackSoundRefs = async()=>[]
      api.trackSound = async()=>null
      for (const key of ['mediaUpdate','savePlayerState','recordPlay','recentKeep','obsClock']) api[key]=async()=>{}
      window.absent = ''
      api.offlineSetFiles=async refs=>refs.map(ref=>ref===absent ? null :
        {file:Number(ref.slice(3)),bytes:duration(ref)*16+44, direct:true,stamp:'source-'+ref,identity:'id-'+ref,duration_ms:duration(ref)})
      api.offlineSetCandidates=async()=>({next:null,rows:[
        {track:tracks[23],analysis:{version:3,data:JSON.stringify(profile(tracks[23].ref))}}
      ]})
      await b.start(tracks.slice(0,21),'TRIAL24')
    }""")
    page.wait_for_function('b.done===b.total && !b.busy && b.rows.length>2')
    run('b.select(45)')
    page.wait_for_function('!b.busy && b.timed && b.minutes===45')
    run("""async () => {
      window.refs = () => b.rows.map(row=>row.track.ref)
      window.original = refs()
      for (const i of [1,original.length-2]) b.toggle(b.rows[i].slot)
      window.middle = Math.floor(original.length/2)
      window.absent = original[middle]
      await b.checkFiles(true)
      if (!b.report?.offer) throw Error('no offer '+b.notice)
      await b.changeFile()
    }""")
    page.wait_for_function('!b.busy && !b.checking && b.swap')
    assert run("refs()[middle]==='sc:24'")
    run("b.changeFile(true)")
    page.wait_for_function('!b.busy && !b.checking && !b.swap')
    assert run("JSON.stringify(original) === JSON.stringify(refs())")
    run("b.checkFiles(true)")
    run("b.changeFile()")
    page.wait_for_function('!b.busy && !b.checking && b.swap')
    expected = run('refs()')
    assert expected[1] == run("original[1]") and expected[-2] == run("original.at(-2)")
    assert expected[run("middle")] == "sc:24"
    planned = run("b.timed.durationMs")
    print('plan', planned, expected, flush=True)
    assert run("b.pins.size === 2 && b.timed.durationMs+b.timed.remainingMs===2700000")
    assert planned == 2700000
    run("b.play()")
    assert run('p.blendOn && p.context===layers.BUILT_SET && p.playing'),run('[b.notice,p.error,p.context,p.playing]')
    started = time.monotonic()
    if args.smoke:
        run("p.seek(134000)")
    (args.out/'timeline.jsonl').write_text('')
    last = -1
    while True:
        sample = run("""()=>({pos:p.pos,ref:p.current?.ref,ms:p.positionMs,phase:p.blend.phase,
          entry:p.entryIds[p.order[p.pos]],rate:p.media?.playbackRate,
          phaseMs:p.blend.phase==='running' && p.blend.next?.plan.sync ? p.blend.phaseErrMs : null,
          played:p.setMap.played.length,playing:p.playing,ended:p.ended,error:p.error})""")
        sample['elapsed'] = round(time.monotonic() - started, 2)
        with (args.out/'timeline.jsonl').open('a') as log:
            print(json.dumps(sample), file=log)
        if sample['pos'] != last or sample['ended']:
            print(sample,flush=True)
        assert sample['pos'] in (last,last+1) and expected[sample['pos']] == sample['ref'],sample
        assert not sample['error'] and not errors,(sample,errors[:3])
        last = sample['pos']
        if args.smoke and last == 1:
            assert sample['played'] == 1
            break
        if sample['ended']:
            assert last == len(expected)-1 and sample['played'] == last
            assert abs(1000 * sample['elapsed'] - planned) < 15000
            dialog = page.get_by_role('dialog', name='Переходы сета')
            dialog.get_by_role('button', name='Повторить переход').first.click()
            dialog.get_by_role('button', name='Остановить').first.wait_for()
            page.wait_for_function('rendered.length>0', timeout=20000)
            render = run('rendered.at(-1)')
            assert render['signal'] and render['ms'] > 27000, render
            print('replay',render,flush=True)
            assert run('p.ended && !p.playing && p.pos') == last
            break
        assert sample['elapsed'] < (80 if args.smoke else 2800)
        page.wait_for_timeout(1000 if args.smoke else 2000)
    browser.close()
