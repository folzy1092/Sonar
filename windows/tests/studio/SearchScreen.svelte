<script>
  import SearchBar from '../../src/app/SearchBar.svelte'
  import Search from '../../src/pages/Search.svelte'
  import TrackMenu from '../../src/app/TrackMenu.svelte'
  import { api } from '../../src/lib/api'
  import { settings } from '../../src/lib/settings.svelte'
  import { theme } from '../../src/theme/theme.svelte'
  import { offline } from '../../src/lib/offline.svelte'
  import { search } from '../../src/app/search.svelte'
  import { router } from '../../src/app/router.svelte'
  import { player } from '../../src/player/player.svelte'
  import { library } from '../../src/lib/library.svelte'
  import { accountScopeChanged } from '../../src/lib/library-scope'
  import { trackMenu } from '../../src/lib/menu.svelte'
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
  let sourceRequests = 0
  const read = []
  const play = []
  const held = []
  const hold = value => new Promise(resolve => held.push(()=>resolve(value)))
  api.recentTracks = api.searchHistory = async () => []
  api.favorites = async () => [song('sc:151','Далёкий берег','Серебро')]
  api.addSearchHistory = async () => {}
  api.localSearch = async q => files.filter(t=>t.title.toLowerCase().includes(q.toLowerCase()))
  api.localTracks = async () => files
  api.offlineTracks = async () => []
  api.preferredTwins = async () => ({})
  api.searchMore = async (q,src) => {
    read.push(['more',q,src])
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
  // Действующая очередь и настоящий addToQueue. Без аудио, записи снимка и вызовов Tauri.
  player.tracks = [song('sc:500','Уже играет')]
  player.order = [0]
  player.saveState = () => {}
  api.cacheTracks = async () => {}
  player.playList = async (rows,i) => { play.push(rows[i].ref) }
  library.load = async () => {}
  offline.on = query.has('offline')
  offline.refs = new Set(files.map(t=>t.ref))
  search.source = 'all'
  router.go('search')
  let scroller = $state()
  $effect(() => { void router.key; scroller?.scrollTo({top:0}) })
  window.audit = {
    read, play, trackMenu,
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
<style>
  header {height:78px;padding:14px 36px;display:flex;align-items:center}
  .scroll {height:calc(100vh - 78px);overflow:auto}
  .page {padding:12px 36px 60px}
</style>
