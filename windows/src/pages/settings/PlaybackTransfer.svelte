<script lang="ts">
  import { onDestroy } from 'svelte'
  import { account, type AccountDevice } from '../../lib/account.svelte'
  import { api, type Track } from '../../lib/api'
  import { offline } from '../../lib/offline.svelte'
  import { serverApi } from '../../lib/server-api'
  import { t } from '../../lib/i18n.svelte'
  import { player } from '../../player/player.svelte'
  import { sendPlayback, receivePlayback, transferable, type Offer } from '../../lib/playback-transfer'
  import '../playlist-actions.css'

  let { devices }: { devices: AccountDevice[] } = $props()
  const peers = $derived(devices.filter(d => !d.current && ['windows','macos','ios','android'].includes(d.platform)))
  let busy = $state(false)
  let message = $state('')
  let incoming = $state<Offer>()
  let generation = $state(0)
  let owner = $state(-1)
  const canSend = $derived(player.playing && player.transferAvailable && transferable(player.current))
  const canReceive = $derived(!player.playing && player.transferAvailable)
  const sameAccount = () => owner === account.sessionGeneration && account.signedIn
  const post = (body: Record<string,unknown>) => {
    if (!sameAccount() || offline.on) return Promise.reject(new Error('session'))
    return serverApi<Offer>('POST','player/handoff',body)
  }

  function cancel() {
    generation++
    if (incoming && sameAccount()) void post({action:'cancel',id:incoming.id}).catch(() => {})
    incoming = undefined
    message = t('Передача отменена')
  }
  onDestroy(cancel)
  $effect(() => {
    if (owner !== -1 && owner !== account.sessionGeneration) {
      incoming = undefined
      message = ''
    }
  })

  async function run(action: 'check' | 'accept' | 'send', target = '') {
    if (busy || offline.on || !account.signedIn) return
    if (action === 'accept' && (!sameAccount() || !incoming || !canReceive)) return
    owner = account.sessionGeneration
    const session = owner, token = ++generation
    const intent = player.intentGeneration
    const entry = player.entryIds[player.order[player.pos]]
    const valid = () => token === generation && intent === player.intentGeneration && session === account.sessionGeneration
    busy = true
    message = ''
    try {
      if (action === 'check') {
        const reply = await post({action:'inbox'})
        if (!valid()) return
        if (reply.phase === 'offered') incoming = reply
        else message = t('Нет входящих передач')
        return
      }
      const current = player.current
      const common = { post, sameAccount: () => session === account.sessionGeneration && sameAccount() }
      const offer = incoming
      incoming = undefined
      let installed = false
      let installedEntry: number | undefined
      const result = action === 'send' && current && canSend ? await sendPlayback(target,{
        ...common, track: current,
        valid: () => valid() && canSend && current.ref === player.current?.ref && player.entryIds[player.order[player.pos]] === entry,
        position: () => Math.round(player.positionMs),
        pause: () => player.transferPause(),
      }) : offer && canReceive ? await receivePlayback(offer,{
        ...common,
        valid: () => valid() && (installed || canReceive),
        prepare: async card => {
          const track: Track = {...card, available:true, artists:[], album:null, cover_url:null, url:null}
          const stream = await api.streamUrl(card.ref,track)
          return {track,stream}
        },
        start: async (track,stream,position,live) => {
          if (!canReceive || !live()) return false
          installed = true
          const attempt = player.receiveTransfer(track,stream,position,live)
          installedEntry = player.entryIds[player.order[player.pos]]
          return attempt
        },
        stop: () => {
          if (installed && installedEntry !== undefined && intent === player.intentGeneration &&
              player.entryIds[player.order[player.pos]] === installedEntry && player.current?.ref === offer.track.ref) player.pause()
        },
      }) : 'incompatible'
      if (generation === token && sameAccount()) {
        message = result === 'playing' ? t('Передача завершена') : result === 'cancelled' ? t('Передача отменена') :
          result === 'incompatible' ? t('Этот трек сейчас нельзя передать') : t('Не удалось передать воспроизведение')
      }
    } catch {
      if (valid()) message = t('Не удалось передать воспроизведение')
    } finally { busy = false }
  }
</script>

{#if peers.length}
  <section aria-label={t('Передать воспроизведение')}>
    {#if busy}
      <p role="status">{message || t('Ждём подтверждения на другом устройстве')}</p>
      <button class="playlist-btn press" disabled={!!message} onclick={cancel}>{t('Отмена')}</button>
    {:else if incoming}
      <span>{incoming.track.artist} — {incoming.track.title}</span>
      <button class="playlist-btn primary press" disabled={!canReceive} onclick={() => run('accept')}>{t('Продолжить здесь')}</button>
      <button class="playlist-btn press" onclick={cancel}>{t('Отмена')}</button>
      {#if !canReceive}<small>{t('Этот трек сейчас нельзя передать')}</small>{/if}
    {:else}
      {#if canSend}
        <span>{t('Передать воспроизведение')}</span>
        {#each peers as peer (peer.id)}
          <button class="playlist-btn press" onclick={() => run('send', peer.id)}>{peer.name}</button>
        {/each}
      {:else if canReceive}
        <button class="playlist-btn press" onclick={() => run('check')}>{t('Проверить входящие')}</button>
      {:else}
        <small>{t('Этот трек сейчас нельзя передать')}</small>
      {/if}
      {#if message}<p role="status">{message}</p>{/if}
    {/if}
  </section>
{/if}
<style>
  section { display:flex; align-items:center; flex-wrap:wrap; gap:var(--sp-2); padding-block:var(--sp-2); overflow-wrap:anywhere }
  button { white-space:normal; height:auto; min-height:38px; padding-block:6px; max-width:100% }
  small, p { color:var(--text-2); margin:0 }
</style>
