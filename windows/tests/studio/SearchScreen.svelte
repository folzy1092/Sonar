<script>
  import QuickOpen from '../../src/app/QuickOpen.svelte'
  import SearchBar from '../../src/app/SearchBar.svelte'
  import Search from '../../src/pages/Search.svelte'
  import TrackMenu from '../../src/app/TrackMenu.svelte'
  import { api } from '../../src/lib/api'
  import { settings } from '../../src/lib/settings.svelte'
  import { theme } from '../../src/theme/theme.svelte'
  import { downloads } from '../../src/lib/downloads.svelte'
  import { offline } from '../../src/lib/offline.svelte'
  import { search } from '../../src/app/search.svelte'
  import { router } from '../../src/app/router.svelte'
  import { player } from '../../src/player/player.svelte'
  import { library } from '../../src/lib/library.svelte'
  import { importJob } from '../../src/lib/import.svelte'
  import { account } from '../../src/lib/account.svelte'
  import { blendAnalysis } from '../../src/player/blend/analyze.svelte'
  import { accountScopeChanged } from '../../src/lib/library-scope'
  import { trackMenu } from '../../src/lib/menu.svelte'
  import { removedTracks } from '../../src/lib/removed-tracks.svelte'
  const query = new URLSearchParams(location.search)
  theme.init()
  settings.verifiedProfileStamp = () => 'fixture'
  settings.mirror('general.language', 'ru')
  settings.mirror('general.similar_autoplay',false)
  settings.mirror('audio.fallback_order',['sc','ym','yt','sp'])
  settings.mirror('search.preferred','sc')
  const song = (ref,title,artist='Синтетика') => ({ref,title,artist,artists:[{name:artist,ref:'sca:studio'}],duration_ms:120000,available:true,
    album:null,cover_url:null,url:null,explicit:false})
  const files = [song('local:1','Аврора (Live)'),song('local:2','Аврора'),song('local:3','Привіт'),song('local:4','Hello')]
  const items = Array.from({length:30},(_,i)=>song('sc:'+(i+1),'Дорога '+(i+1)))
  if (query.has('versions')) files.push(song('local:99','Пример'))
  if (query.has('edges')) {
    files.splice(0, files.length)
    for (const prefix of ['Ёж', 'С'.repeat(122)]) {
      for (let i=1; i<=20; i++) files.push(song('local:'+(files.length+1), prefix+' '+i, 'A'))
    }
    files.push(song('local:41','Ё','Z'), song('local:42','Ёж','Z'), song('local:43','С'.repeat(122),'Z'))
    files.push(song('local:44','Север','Z'))
  }
  let sourceRequests = 0
  const read = []
  const play = []
  const resolved = []
  const additions = []
  const saved = []
  const twinRequests = []
  const versionQueue = []
  const cards = new Map()
  let scans = 0
  const held = []
  const hold = value => new Promise(resolve => held.push(()=>resolve(value)))
  if (query.has('storage')) downloads.refs = new Set(['sc:4'])
  api.trackAudioStorage = async ref => {
    if (ref === 'sc:5' && query.has('storage')) return hold('downloaded')
    return ({'sc:1':'downloaded','sc:2':'temporary','sc:3':'prepared'})[ref] ?? 'online'
  }
  api.recentTracks = api.searchHistory = async () => []
  api.favorites = async () => [song('sc:151','Далёкий берег','Серебро')]
  api.addSearchHistory = async () => {}
  api.localSearch = async (q,limit) => files.filter(t=>t.title.toLowerCase().includes(q.toLowerCase())).slice(0,limit)
  api.localTracks = async () => { scans++; return files }
  api.offlineTracks = async () => query.has('edges') ? [song('local:44','Север feat. X')] : []
  api.servicesList = async () => [{id:'sc', connected:true}]
  api.resolveLink = async url => {
    const title = url.split('/').at(-1)
    resolved.push(title)
    return { kind:'playlist', playlist:{ ref:'scpl:'+title, title, owner:'Синтетика', track_count:1, cover_url:null } }
  }
  api.servicePlaylist = async ref => {
    additions.push(ref)
    return new Promise(resolve => cards.set(ref, () => resolve({tracks:[song('sc:123',ref)]})))
  }
  api.importCreate = async (name,ref) => {
    saved.push(ref)
    return { id:'fixture:'+name, name }
  }
  library.refreshPlaylists = async () => {}
  api.preferredTwins = async (...args) => { twinRequests.push(args); return {} }
  api.searchMore = async (q,src) => {
    read.push(['more',q,src])
    if (query.has('versions') && q.startsWith('Синтетика')) throw new Error('unexpected searchMore request')
    if (q === 'новый') throw new Error('fixture')
    if (q === 'артисты') return {
      artists: Array.from({length: 17}, (_, i) => ({name: 'Имя ' + i, ref: 'sca:' + (i+10), avatar_url: null})),
      albums: [], playlists: [],
    }
    const artists = q === 'первый' ? [{name:'Старая карточка',ref:'sca:1',avatar_url:null}] : []
    return {artists,albums:[],playlists:[]}
  }
  api.search = async (q,src) => {
    read.push(['search',q,src])
    if (query.has('versions') && q.startsWith('Синтетика')) {
      if (q === 'Синтетика Пример (Clean)') return src === 'ym' ? [song('ym:fixture','Пример (Clean)')] : []
      if (src === 'ym') return [song('ym:fixture','Пример (Clean)'), {...song('ym:marked','Пример'), explicit:true}]
      if (src === 'sc') return [song('sc:fixture','Пример (Clean)'), song('sc:unknown','Пример'), song('sc:fixture','Пример (Clean)')]
      if (src === 'yt') return [song('yt:fixture','Пример'),{...song('yt:unavailable','Пример (Remix)'),available:false}]
      throw new Error('Spotify не подключён')
    }
    if (query.has('edges')) return q.toLowerCase() === 'север' ? [song('sc:76','Север feat. X'),song('sc:76','Север')] : []
    if (q === 'смена') {
      if (src === 'sc' && ++sourceRequests > 1) return [song('sc:77','Новый источник')]
      return hold([song(src+':88','Старый источник')])
    }
    if (q === 'авроар') throw new Error('fixture')
    if (q === 'медленно') return hold([song(src+':99','Поздняя запись')])
    if (q === 'дорога') return src === 'sc' ? items : []
    if (q === 'звезда') return src === 'sc' ? [song('sc:31','Звезда 2026')] : [song(src+':32','Звезда')]
    return [song(src+':1',q)]
  }
  // Платформы с постраничным API запрашивают категории независимо.
  api.searchPage = async (q,src,kind,cursor) => {
    const rows = { tracks:[], artists:[], albums:[], playlists:[] }
    if (kind === 'tracks') rows.tracks = await api.search(q,src)
    else rows[kind] = (await api.searchMore(q,src))[kind]
    return { items:rows, nextCursor:null, exhausted:true }
  }
  // Действующая очередь и настоящий addToQueue. Без аудио, записи снимка и вызовов Tauri.
  player.tracks = [song('sc:500','Уже играет')]
  player.order = [0]
  player.saveState = () => {}
  api.cacheTracks = async () => {}
  player.playList = async (rows,i) => { play.push(rows[i].ref); if (query.has('versions')) versionQueue.push(rows.map(row=>row.ref)) }
  library.load = async () => {}
  offline.on = query.has('offline')
  offline.refs = new Set(files.map(t=>t.ref))
  search.source = 'all'
  router.go('search')
  let scroller = $state()
  $effect(() => { void router.key; scroller?.scrollTo({top:0}) })
  // TRIAL13. Ответы A можно выдать в любом порядке уже после показа B.
  let owner = 'A'
  const writes = []
  let finishImport
  if (query.has('switch')) {
    settings.verifiedProfileStamp = () => owner
    api.importCheckpoint = async (stamp, op) => {
      if (op.kind !== 'read') writes.push([stamp, op])
      return null
    }
    api.importCancel = async () => {}
    api.importLink = async (link, _, stamp) => {
      const track = song('sc:'+stamp, 'Импорт '+stamp)
      const result = {
        head:{source:link,service:'sc',owner:stamp,title:track.title,total:1,album:false,cover_url:null},
        tracks:[track],steps:[{index:0,status:'found',track}],
      }
      if (stamp === 'B') return result
      return new Promise(resolve => { finishImport = () => resolve(result) })
    }
    api.cacheTracks = async items => { writes.push([owner, items]) }
    api.addSearchHistory = async (item, stamp) => { writes.push([stamp, item]) }
  }
  if (query.has('filters')) {
    account.checked = true
    account.signedIn = true
    account.server = 'https://fixture.invalid'
    account.user = {id:'a', username:'test'}
    const base = Array.from({length:40}, (_,i) => ({
      ...song('sc:'+(i+1),'Север '+(i+1)),release_year:i%2 === 0 ? 2024 : 2023, duration_ms:(120+i)*1000,
    }))
    offline.refs = new Set(base.slice(0,8).map(row=>row.ref))
    api.search = async (_,src) => src === 'sc' ? base : []
    api.blendGet = async () => ({})
    blendAnalysis.peek = ref => ref === 'sc:3' ? {bpm:120,key:0} : undefined
    window.filtersFixture = { search, account }
  }
  window.audit = {
    api,
    get pending() { return Boolean(finishImport) && held.length > 0 },
    get current() { return importJob.state.head?.title },
    writes,
    begin() { this.oldRead = importJob.start('scpl:1') },
    async nextOwner() {
      owner = 'B'
      accountScopeChanged(true)
      await importJob.start('scpl:2')
    },
    async complete() { finishImport(); await this.oldRead },

    downloads, read, play, trackMenu, resolved, additions, saved, twinRequests, versionQueue,
    settings, search, router, removedTracks,
    get scans() { return scans },
    finish(ref) { cards.get('scpl:'+ref)?.() },
    // Для проверки больших библиотек. Виртуальные ответы без IPC и реальной сети.
    useLibrary(tracks, metrics) {
      offline.on = true
      offline.refs = new Set(tracks.map(t => t.ref))
      api.localTracks = async () => { metrics.local++; return [] }
      api.offlineTracks = async () => { metrics.pool++; return tracks }
    },
    setQuery(q) { search.query = q },
    setOffline(value) { offline.apply(value) },
    away() { router.go('home') },
    get queue() { return player.order.slice(1).map(i => player.tracks[i].ref) },
    release: () => held.splice(0).forEach(f => f()),
    account: () => accountScopeChanged(true),
    serviceChanged: () => { search.invalidateServices(); trackMenu.close() },
  }
</script>
{#if router.page === 'search'}
  <header><SearchBar/></header>
{/if}
<div class="scroll" bind:this={scroller}>
  {#key router.key}
    {#if router.page === 'search'}<div class="page"><Search/></div>
    {:else}<button onclick={()=>router.back()}>Назад</button>{/if}
  {/key}
</div>
<TrackMenu/>
{#if query.has('edges')}<QuickOpen/>{/if}
<style>
  header {height:78px;padding:14px 36px;display:flex;align-items:center}
  .scroll {height:calc(100vh - 78px);overflow:auto}
  .page {padding:12px 36px 60px}
</style>
