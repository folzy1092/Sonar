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
  import { account } from '../../src/lib/account.svelte'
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
  account.checked = true
  account.server = 'https://example.invalid'
  settings.verifiedProfileStamp = () => 'fixture'
  tempo.rate = Number(q.get('rate') || 1)
  tempo.keep = !q.has('once')
  const names = ['Медленный свет','Точка на карте','Долина','Северный берег','Шаг за шагом','Мост','Вечерний трамвай','Первая звезда']
  const tracks = Array.from({length:Number(q.get('n') || 48)}, (_,i) => ({
    ref:'sc:'+(q.has('adjacent') ? 1+Math.floor(i/2) : q.has('dupes') && [3,8].includes(i) ? 1 : i+1), item_id:'item-'+(i+1), title:names[i%names.length]+' · '+(i+1), artist:'Синтетика', artists:[],
    duration_ms:q.has('unknown') ? 0 : q.has('huge') ? 1270000 : 180000, available:true, album:null, cover_url:null, url:null, explicit:false,
  }))
  if (q.has('queue')) {
    player.tracks = [tracks[1], tracks[3], tracks[2], tracks[0]]
    player.order = [2,1,3,0]
    player.entryIds = [31,32,33,34]
    player.pos = 0
    player.manualIndices = new Set([3,0])
    player.playing = true
    player.blend.current = {from:tracks[2], to:tracks[3], plan:{type:'smooth'}}
  }
  if (q.has('shuffle')) player.shuffle = true
  const snapshot = () => ({
    order: player.order.slice(), entries: player.entryIds.slice(), manual: [...player.manualIndices],
    pos: player.pos, playing: player.playing, generation: player.intentGeneration, shuffle: player.shuffle,
    pair: [player.blend.current?.from.item_id, player.blend.current?.to.item_id],
    tracks: player.tracks.map(track => track.item_id),
  })
  const levels = [65,10,80,35,50,25,90,0,60,15,95,40,55,20,100,5,70,30]
  function profile(ref) {
    const n = 90
    const fill = v => Array(n).fill(v)
    return {version:2,ref,durationMs:180000,startMs:0,endMs:180000,bpm:120,bpmConf:.9,beatMs:500,
      firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,loudness:q.has('energy') ? -18 + .12 * levels[(Number(ref.slice(3))-1) % levels.length] : -10,
      bars:{energy:fill(.5),low:fill(.5),mid:fill(.3),onsets:fill(.5),kicks:fill(0x1111)},
      phrases:['intro','body','build','drop','body','outro'].map((kind,i)=>({bar:i*16,kind}))}
  }
  const calls = { probes:0, pages:0, requests:0, reads:0, plays:[], saved:[], writes:[], savedSlots:[], playedSlots:[] }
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
    const sound = {rate:q.has('dupes') ? 1 : 2, pitch:0, linked:false, reverb:0, eq:null}
    return q.has('delay') ? hold(sound) : sound
  }
  settings.set = (key,value) => calls.writes.push([key,value])
  library.load = library.refreshPlaylists = async () => {}
  if (q.has('blocked')) library.roomForPlaylist = () => false
  player.playList = async rows => {
    calls.plays.push(rows.map(row=>row.ref))
    calls.playedSlots.push(rows.map(row=>row.item_id))
  }
  api.createPlaylist = async (name, rows) => {
    calls.saved.push(rows.map(row=>row.ref))
    calls.savedSlots.push(rows.map(row=>row.item_id))
    return {id:'fixture',name}
  }
  // G05. Индекс ещё содержит старый файл №4. При проверке его реальный размер уже другой.
  const absent = new Set(['sc:4'])
  const backup = { ...tracks[0], ref:'sc:18', item_id:'item-18', title:'Тихая пристань · 18',
    duration_ms:q.has('over') ? 960_000 : 180_000 }
  api.offlineSetFiles = async refs => {
    calls.probes++
    return refs.map(ref => absent.has(ref) ? null : {file:Number(ref.slice(3)),bytes:550036,
      direct:true, stamp:'source-'+ref, identity:'id-'+ref, duration_ms: ref === backup.ref ? backup.duration_ms : 180000})
  }
  api.offlineSetCandidates = async (_ms, _refs, offset) => {
    calls.pages++
    if (offset === 0) return { rows:[], next:8 }
    const a = { ...profile(backup.ref), durationMs:backup.duration_ms, endMs:backup.duration_ms }
    return { next:null, rows:[
      { track:backup, analysis:{ version:2, data:JSON.stringify(a) } },
      { track:{ ...backup, ref:'sc:17', item_id:'item-17', title:'Резерв · 17' }, analysis:null },
    ] }
  }
  const noop = () => {}
  window.audit = {
    calls, setBuilder, tracks, snapshot, levels, absent,
    release: () => held.splice(0).forEach(f=>f()),
    account: () => accountScopeChanged(true),
  }
</script>
<SelectBar {tracks} total={tracks.length} title="На закате" removable={null} onall={noop} onnone={noop} onclose={noop} onremove={noop}/>
<SetBuilder/>
