// Только Vite. Аудио идёт из временного Rust-профиля через штатный /file.
import { mount, unmount } from 'svelte'
import { offline } from '../../src/lib/offline.svelte'
import { downloads } from '../../src/lib/downloads.svelte'
import Storage from '../../src/pages/settings/Storage.svelte'
import '../../src/components/settings/settings-row.css'

export async function start(initial) {
  if (location.hostname !== '127.0.0.1' || window.__TAURI_INTERNALS__) throw Error('fixture only')
  const { player:p, api, settings } = window.fixture
  const { account, blendAnalysis, setBuilder:b } = window.layers
  await p.pendingQueueRestore
  for (const name of ['play','pause','seek','toggle']) delete p[name]
  for (const [key,value] of Object.entries({'audio.blend':true,'audio.blend_type':'auto',
    'audio.blend_timing':'auto','audio.blend_length':8,'audio.crossfade':6,
    'general.similar_autoplay':false,'general.restore':'none','storage.cache_tracks':true})) settings.mirror(key,value)
  settings.verifiedProfileStamp = () => 'trial14'
  account.checked = true
  const {current, tracks, port} = initial
  const durationMs = tracks[0].duration_ms
  // Синтетические карты для тестовых тонов, 32 такта. Выбор переходов делает плеер.
  function profile(ref) {
    const fill = n => Array(durationMs/2000).fill(n)
    return {version:3, ref, durationMs, startMs:0, endMs:durationMs, bpm:120, bpmConf:.97,
      beatMs:500, firstBeatMs:0, downbeat:0, gridStable:true, key:0,keyConf:.8,loudness:-18,
      localLufs:Array(durationMs/1000).fill(-18),
      bars:{energy:fill(.5),low:fill(.5),mid:fill(.3),onsets:fill(.5),kicks:fill(0x1111),highAttack:fill(.1)},
      phrases:['intro','body','body','outro'].map((kind,i)=>({bar:i*8,kind}))}
  }
  blendAnalysis.request = async ref=>profile(ref)
  blendAnalysis.cancel = ()=>{}
  p.blendAnalysisOf = profile
  const url = ref => 'http://127.0.0.1:'+port+'/file?ref='+encodeURIComponent(ref)
  api.streamUrl = async ref=>({url:url(ref),kind:'file',quality:'PCM',via:null,source:null})
  api.blendSource = async ref=>({url:url(ref),temp:false})
  api.trackSoundRefs = api.localChoices = api.localTracks = async()=>[]
  api.trackSound = async()=>null
  for (const key of ['mediaUpdate','savePlayerState','recordPlay','recentKeep','obsClock']) api[key]=async()=>{}
  api.searchHistoryCount = async()=>0
  let usage = initial.usage
  api.storageUsage = async()=>({lyrics:0,lyrics_bytes:0,lyrics_clearable:0,db_bytes:0,
    track_prefs:0,blend:0,blend_bytes:0,...usage})
  api.wavePortion = async()=>[tracks[0], tracks[2]]
  api.favorites = async()=>[tracks[1]]
  api.downloadTracks = async rows=>{
    const failure = await window.downloadBatch(rows.map(t=>t.ref))
    usage = failure.usage
    downloads.queue = failure.queue
    // Вне Tauri нет события обновления индекса. Повторно читаем снимок тем же экраном.
    await unmount(storage)
    storage = mount(Storage,{target})
    return rows.length
  }
  api.clearStorage = async(kind, refs)=>{
    if (kind !== 'tracks') throw Error('unexpected kind')
    const cleared = await window.clearAudio(refs)
    usage = cleared.usage
    return cleared.freed
  }
  let ready
  api.downloadsRetry = async()=>{
    ready = await window.retryMissing()
    downloads.queue = ready.queue
    api.offlineRefs = async()=>ready.refs
    api.offlineSetFiles = async refs=>refs.map(ref=>ready.files[tracks.findIndex(t=>t.ref===ref)] ?? null)
    await offline.refresh()
    offline.apply(true)
  }
  await p.playList([{...tracks[0],ref:current,title:'Текущий трек'}],0,'selection')
  const media = p.media
  const target = document.createElement('section')
  target.style.cssText = 'position:fixed;inset:0;z-index:1000000;overflow:auto;background:var(--bg);padding:16px'
  document.body.appendChild(target)
  let storage = mount(Storage, {target})
  function signal() {
    if (!p.analyser) return 0
    const data = new Float32Array(p.analyser.fftSize)
    p.analyser.getFloatTimeDomainData(data)
    return Math.max(...data.map(Math.abs))
  }
  Object.assign(window,{p,b,offline,media,signal, async build(){
    await unmount(storage)
    target.remove()
    await b.start(ready.tracks,'TRIAL14')
  }})
}
