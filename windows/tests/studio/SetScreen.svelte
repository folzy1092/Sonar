<script>
  import SelectBar from '../../src/components/SelectBar.svelte'
  import SetBuilder from '../../src/app/SetBuilder.svelte'
  import { STYLES } from '../../src/theme/style'
  import { theme } from '../../src/theme/theme.svelte'
  import { settings } from '../../src/lib/settings.svelte'
  import { library } from '../../src/lib/library.svelte'
  import { api } from '../../src/lib/api'
  import { player } from '../../src/player/player.svelte'
  import { tempo } from '../../src/player/tempo.svelte'
  import { blendAnalysis } from '../../src/player/blend/analyze.svelte'
  import { setBuilder } from '../../src/player/blend/set-builder.svelte'
  import { accountScopeChanged } from '../../src/lib/library-scope'
  const q = new URLSearchParams(location.search)
  const style = STYLES.find(s => s.id === q.get('theme')) ?? STYLES[0]
  settings.mirror('general.language', q.get('lang') || 'ru')
  settings.mirror('appearance.style', style.id)
  for (const [key, value] of Object.entries(style.axes)) settings.mirror('appearance.' + key, value)
  settings.mirror('appearance.mode', q.get('mode') || 'dark')
  theme.init()
  settings.mirror('audio.blend_timing', 'auto')
  settings.mirror('audio.blend_type', 'auto')
  settings.mirror('audio.blend_length', 10)
  settings.mirror('audio.blend_cut', 16)
  settings.mirror('audio.blend_tempo', 8)
  settings.mirror('audio.blend_key', true)
  settings.mirror('audio.crossfade', 6)
  settings.verifiedProfileStamp = () => 'fixture'
  tempo.rate = Number(q.get('rate') || 1)
  tempo.keep = !q.has('once')
  const names = ['Медленный свет','Точка на карте','Долина','Северный берег','Шаг за шагом','Мост','Вечерний трамвай','Первая звезда']
  const tracks = Array.from({length:Number(q.get('n') || 48)}, (_,i) => ({
    ref:'sc:'+(i+1), title:names[i%names.length]+' · '+(i+1), artist:'Синтетика', artists:[],
    duration_ms:q.has('unknown') ? 0 : q.has('huge') ? 1270000 : 180000, available:true, album:null, cover_url:null, url:null, explicit:false,
  }))
  function profile(ref) {
    const n = 90
    const fill = v => Array(n).fill(v)
    return {version:2,ref,durationMs:180000,startMs:0,endMs:180000,bpm:120,bpmConf:.9,beatMs:500,
      firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,loudness:-10,
      bars:{energy:fill(.5),low:fill(.5),mid:fill(.3),onsets:fill(.5),kicks:fill(0x1111)},
      phrases:['intro','body','build','drop','body','outro'].map((kind,i)=>({bar:i*16,kind}))}
  }
  const calls = { requests:0, reads:0, plays:[], saved:[], writes:[] }
  const held = []
  const hold = value => new Promise(resolve => held.push(() => resolve(value)))
  blendAnalysis.request = async ref => {
    calls.requests++
    if (q.has('wait')) return hold(null)
    return q.has('none') || q.has('huge') || q.has('unknown') ? null : profile(ref)
  }
  blendAnalysis.cancel = () => {}
  api.trackSoundRefs = async () => {
    if (q.has('error')) throw new Error('fixture')
    return q.has('own') ? ['sc:1'] : []
  }
  api.trackSound = async () => {
    calls.reads++
    const sound = {rate:2, pitch:0, linked:false, reverb:0, eq:null}
    return q.has('delay') ? hold(sound) : sound
  }
  settings.set = (key,value) => calls.writes.push([key,value])
  library.load = library.refreshPlaylists = async () => {}
  player.playList = async rows => { calls.plays.push(rows.map(row=>row.ref)) }
  api.createPlaylist = async (name, rows) => {
    calls.saved.push(rows.map(row=>row.ref))
    return {id:'fixture',name}
  }
  const noop = () => {}
  window.audit = {
    calls, setBuilder, tracks,
    release: () => held.splice(0).forEach(f=>f()),
    account: () => accountScopeChanged(true),
  }
</script>
<SelectBar {tracks} total={tracks.length} title="На закате" removable={null} onall={noop} onnone={noop} onclose={noop} onremove={noop}/>
<SetBuilder/>
