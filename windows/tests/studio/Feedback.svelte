<script>
  import { onMount } from 'svelte'
  import BlendButton from '../../src/player/BlendButton.svelte'
  import ConfirmDialog from '../../src/app/ConfirmDialog.svelte'
  import { party } from '../../src/player/blend/party.svelte'
  import { player } from '../../src/player/player.svelte'
  import { STYLES } from '../../src/theme/style'
  import { theme } from '../../src/theme/theme.svelte'
  import { settings } from '../../src/lib/settings.svelte'
  import { account } from '../../src/lib/account.svelte'
  import { blendRatings } from '../../src/player/blend/ratings.svelte'
  import { blendAnalysis } from '../../src/player/blend/analyze.svelte'
  import { pairNotes } from '../../src/player/blend/pair-notes.svelte'
  import { privateSession } from '../../src/lib/private-session.svelte'
  import { api } from '../../src/lib/api'
  import { accountScopeChanged } from '../../src/lib/library-scope'
  const q = new URLSearchParams(location.search)
  const reason = q.get('issue') || 'entry'
  const [energy, tempoB, mid] = ({entry:[.5,128,.3],voice:[.6,128,.6],tempo:[.9,124,.3],bass:[.3,126,.3],length:[.3,126,.3]})[reason]
  settings.verifiedProfileStamp = () => 'test-owner'
  settings.mirror('general.language',q.get('lang')||'ru')
  const style = STYLES.find(s => s.id === q.get('theme')) ?? STYLES[0]
  settings.mirror('appearance.style', style.id)
  for (const [key, value] of Object.entries(style.axes)) settings.mirror('appearance.' + key, value)
  settings.mirror('appearance.mode',q.get('mode')||'dark')
  theme.init()
  settings.mirror('audio.blend', true)
  settings.mirror('audio.blend_timing', 'auto')
  settings.mirror('audio.blend_type', 'auto')
  settings.mirror('audio.blend_length', 10)
  settings.mirror('audio.blend_cut', 16)
  settings.mirror('audio.blend_tempo',6)
  settings.mirror('audio.blend_key',true)
  account.user = { id:'owner-a', username:'studio' }
  account.server = 'https://test.invalid'
  account.signedIn = true
  account.checked = true
  account.reachable = true
  window.writes = []
  api.blendRate = async (...args) => { window.writes.push(args) }
  api.blendBalance = async () => ({})
  const fill = n => Array(64).fill(n)
  function profile(ref,bpm) {
    const beatMs=60000/bpm, endMs=beatMs*4*64
    const low=fill(.5)
    if (ref==='sc:1' && (reason==='bass'||reason==='length')) low.fill(0,56,62)
    return {version:1,ref,durationMs:endMs+2000,startMs:0,endMs,bpm,bpmConf:.9,beatMs,firstBeatMs:0,downbeat:0,gridStable:true,key:0,keyConf:.8,loudness:-10,
      bars:{energy:fill(energy),low,mid:fill(mid),onsets:fill(.5)},phrases:['intro','body','drop','outro'].map((kind,i)=>({bar:i*16,kind}))}
  }
  const analyses = {'sc:1':profile('sc:1',128),'sc:2':profile('sc:2',tempoB)}
  blendAnalysis.state = () => 'ready'
  blendAnalysis.peek = ref => analyses[ref]
  // Стенд работает с синтетической очередью и готовым планом. Доступность проверяет набор подписок.
  if (!q.has('party')) Object.defineProperty(player, 'blendOn', { value: true })
  player.blendHost.analysis = ref => analyses[ref]
  player.blendHost.vocals = () => undefined
  player.blendHost.sound = async () => ({rate:1,pitch:0,linked:false})
  player.tracks = ['Стеклянный берег', 'Летний дождь'].map((title,i)=>({ref:'sc:'+(i+1),title,artist:'Студия',duration_ms:122000,available:true}))
  if (q.has('preview')) {
    player.tracks = player.tracks.map((track,i) => {
      const ref=(q.has('cache')?'sc:':'local:')+(i+1)
      analyses[ref] = {...analyses[track.ref],ref}
      return {...track,ref}
    })
    player.audio = new Audio()
    player.ctx = new AudioContext()
    player.mix = player.ctx.createGain()
    player.mix.connect(player.ctx.destination)
    // Файлы для /file отдаёт локальный сценарий Playwright.
    api.blendSource = async ref => ({url:location.origin+'/file?ref='+encodeURIComponent(ref),temp:false})
    api.blendPreviewSource = async ref => ({url:location.origin+'/preview?ref='+encodeURIComponent(ref),temp:false})
    window.cancelPreview = () => player.audio.dispatchEvent(new Event('seeking'))
  }
  player.order=[0,1]
  player.pos=0
  const deckA = {el:{currentTime:60}}
  function step() {
    const a=player.current, b=player.upNext[0]
    player.blend.consider({a,b,deckA,posMs:60000,durMs:122000,enabled:player.blendOn,rateA:1,linkedA:false})
    const next=player.blend.next
    if (next && !q.has('preview') && !blendRatings.ask && !privateSession.active) {
      const feedback=q.get('baseline')==='yes' ? undefined : next.feedback
      blendRatings.open({ from:a,to:b,kind:next.plan.kind,feedback })
    }
    document.documentElement.dataset.ready=String(!!next)
    document.documentElement.dataset.owner=String(account.user?.id)
    document.documentElement.dataset.count=String(next ? pairNotes.count : -1)
    window.testResult=next && {mode:next.plan.kind,inMs:next.plan.inMs,outMs:next.plan.outMs,overlapMs:next.overlapMs,sync:next.plan.sync,vocal:next.plan.parts.vocal,count:pairNotes.count}
  }
  // G06. Настоящие Player, BlendButton и PartyStore. Изолированы транспорт, хранилище и карты.
  let revision = $state(0)
  if (q.has('party')) {
    if (!q.has('locked')) {
      account.user = null
      account.signedIn = false
    }
    settings.mirror('audio.blend', false)
    const track = n => ({ref:'sc:'+n, title:['','Берег','Дождь','Сад','Вечер','Стекло','Мост'][n], artist:'Студия',duration_ms:180000,available:true})
    player.saveState = () => {}
    player.load = async () => {}
    player.finishPlay = () => {}
    api.cacheTracks = async () => {}
    const asked = []
    const ready = new Set()
    blendAnalysis.party = async refs => { asked.push(...refs) }
    blendAnalysis.state = ref => { void revision; return ready.has(ref) ? 'ready' : 'queued' }
    blendAnalysis.peek = ref => ready.has(ref) ? analyses[ref] : undefined
    const source = (q.get('list') || '1234').split('').map(n=>track(+n))
    const ctx = q.has('room') ? 'room:fixture' : 'playlist:fixture'
    player.playList(source,0,ctx,'Вечер')
    player.durationMs=180000
    player.playing=true
    player.positionMs=27000
    party.init()
    window.live = {
      player, party, asked, track, source,
      add: ns => player.addToQueue(ns.map(track),true),
      analyze: n => {
        const ref=track(n).ref
        analyses[ref] = profile(ref,128)
        ready.add(ref)
        revision++
      },
      snapshot: () => ({
        refs:player.order.map(i=>player.tracks[i].ref), ids:player.order.map(i=>player.entryIds[i]),
        manual:player.order.map(i=>player.manualIndices.has(i)), pos:player.pos, ms:player.positionMs,
        context:player.context, title:player.contextTitle, active:!!party.active, playing:player.playing,
      }),
    }
  }
  onMount(() => {
    if (q.has('party')) return
    const t=setInterval(step, 40)
    return () => clearInterval(t)
  })
  window.setLanguage = lang => settings.mirror('general.language',lang)
  window.changeOwner = id => {
    accountScopeChanged(true)
    account.user = { id,username:'studio' }
  }
  window.privacy = on => privateSession.set(on)
</script>
<main><BlendButton /></main>
<ConfirmDialog />
<style>
  main { position:fixed; bottom:16px; right:40px; }
</style>
