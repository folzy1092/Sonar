<script lang="ts">
  import { untrack } from 'svelte'
  import ResumeCard from '../components/ResumeCard.svelte'
  import { api, type Playlist } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { library } from '../lib/library.svelte'
  import { captureLibraryScope } from '../lib/library-scope'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { settings } from '../lib/settings.svelte'
  import { formatTime, player } from '../player/player.svelte'
  import { ownList } from '../player/playlist-queue'
  import { continueDetails } from '../player/continue-context'

  let busy = $state(false)
  let list = $state.raw<Playlist | null>(null)
  const track = $derived(player.canContinueAtHome ? player.current : null)
  const context = $derived(track && player.context)
  const slot = $derived(player.entryIds[player.order[player.pos]])
  const id = $derived(ownList(context))
  const hidden = $derived(id && settings.get('privacy.hidden_playlists').includes(id))
  const details = $derived(track && context && !hidden
    ? continueDetails(track, context, player.contextTitle, list, myQuotasOn()) : null)

  $effect(() => {
    list = null
    if (!id || hidden) return
    void library.version
    const current = captureLibraryScope()
    let alive = true
    const key = id
    untrack(() => void api.playlist(key).then(value => {
      if (alive && current()) list = value
    }).catch(() => {}))
    return () => { alive = false }
  })

  async function resume() {
    if (!details || busy) return
    const current = captureLibraryScope(), expected = slot, key = context, row = track
    const generation = player.intentGeneration
    busy = true
    try {
      if (id) {
        const fresh = await api.playlist(id).catch(() => null)
        if (!current() || slot !== expected || key !== context || row !== track) return
        list = fresh
      }
      if (current() && details && player.canContinueAtHome && player.intentGeneration === generation) await player.play()
    } finally {
      busy = false
    }
  }
</script>

{#if track && details}
  <section class="continue-here">
    <ResumeCard kind="continue" cover={track.cover_url} title={[t('Продолжить'), track.title].join(' · ')}
      detail={[details.title,t('Трек {n}', {n:details.number}),formatTime(player.positionMs)].join(' · ')} {busy} {resume} />
  </section>
{/if}

<style>
  .continue-here { margin-top: var(--head-gap); }
</style>
