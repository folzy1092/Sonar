<script lang="ts">
  import { onMount } from 'svelte'
  import IconButton from '../components/IconButton.svelte'
  import { t } from '../lib/i18n.svelte'
  import '../pages/playlist-actions.css'
  import { player } from './player.svelte'
  import { signalRows } from './signal-info'

  let { onclose }: { onclose: () => void } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  let data = $state.raw(player.signalSnapshot())
  onMount(() => {
    const el = dialog
    const opener = document.activeElement
    el.showModal()
    const timer = setInterval(() => { data = player.signalSnapshot() }, 450)
    return () => {
      clearInterval(timer)
      el.close()
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus({ preventScroll: true })
    }
  })
</script>

<dialog closedby="any" bind:this={dialog} class="playlist-dialog signal" aria-labelledby={uid}
  oncancel={e => { e.preventDefault(); onclose() }} onkeydown={e => e.stopPropagation()}>
  <header>
    <h2 id={uid}>{t('Что реально играет')}</h2>
    <IconButton icon="x" label={t('Закрыть')} onclick={onclose} />
  </header>
  {#if data && player.current?.ref === data.ref}
    <dl>
      {#each signalRows(data) as [label, value] (label)}
        <div><dt>{label}</dt><dd>{value}</dd></div>
      {/each}
    </dl>
  {:else}
    <p role="status">{t('Сведения появятся после начала воспроизведения')}</p>
  {/if}
</dialog>

<style>
  dialog.signal { width: min(482px, 100vw - 24px); padding: var(--sp-4) }
  header, dl div { display: flex; align-items: baseline; gap: var(--sp-3); justify-content: space-between }
  header { align-items: center }
  h2 { font-size: var(--fs-sub); margin: 0 }
  dl { margin: var(--sp-2) 0 0; overflow: auto }
  dl div { padding-block: var(--sp-2) }
  dt { color: var(--text-2) }
  dd { margin: 0; font-weight: 600; max-width: 55%; text-align: end; font-variant-numeric: tabular-nums }
</style>
