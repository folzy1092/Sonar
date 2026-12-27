<script lang="ts">
  import { onMount } from 'svelte'
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'
  import { freeName } from '../lib/playlist-copy'
  import { toast } from '../lib/toast.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import { player, formatTime } from '../player/player.svelte'
  import { forgetQueue, queueLabels, type QueueLabel } from '../player/queue-shelf'
  import IconButton from './IconButton.svelte'

  let { owner, close }: { owner: string; close: () => void } = $props()
  let queues = $state.raw<QueueLabel[]>([])
  let name = $state('')
  let busy = $state(true)
  const nextName = $derived(freeName(name.trim(), queues.map(q => q.name), 80))

  async function refresh() {
    try { queues = await queueLabels(owner) }
    catch { toast.show(t('Не удалось открыть очередь')) }
    finally { busy = false }
  }

  onMount(() => { void refresh() })

  async function remember(event: SubmitEvent) {
    event.preventDefault()
    if (busy || !name.trim() || owner !== player.queueShelf) return
    busy = true
    try {
      if (!await player.remember(nextName)) return toast.show(t('Не удалось сохранить'))
      name = ''
      await refresh()
    } catch { toast.show(t('Не удалось сохранить')) }
    finally { busy = false }
  }

  async function openQueue(title: string) {
    if (busy || owner !== player.queueShelf) return
    busy = true
    try {
      if (await player.recall(title)) return close()
      toast.show(t('Не удалось открыть очередь'))
    } catch { toast.show(t('Не удалось открыть очередь')) }
    finally { busy = false }
  }

  async function remove(title: string) {
    if (busy || !await confirm.ask({
      title: t('Удалить очередь «{name}»?', { name: title }), yes: t('Удалить'), no: t('Отмена'), danger: true,
    }) || owner !== player.queueShelf) return
    busy = true
    try { await forgetQueue(owner, title); await refresh() }
    catch { toast.show(t('Не удалось сохранить')) }
    finally { busy = false }
  }
</script>

<div class="shelf" aria-busy={busy}>
  <span>{t('Очереди хранятся на этом ПК и открываются на паузе.')}</span>
  {#if player.current}
    <form onsubmit={remember}>
      <input type="text" aria-label={t('Название очереди')} placeholder={t('Название очереди')}
        bind:value={name} disabled={busy} maxlength="80" autocomplete="off" />
      <IconButton icon="bookmark" label={t('Сохранить')} size={17} disabled={busy || !name.trim()} />
    </form>
  {/if}
  {#each queues as item (item.name)}
    <div class="entry">
      <button class="press" disabled={busy || player.transitioning} onclick={() => openQueue(item.name)}>
        <b>{item.name}</b>
        <span>{item.title} · {formatTime(item.positionMs)} · {tracksText(item.count)}{item.shuffle ? ' · ' + t('Перемешивание: вкл') : ''}</span>
      </button>
      <IconButton icon="trash" label={t('Удалить очередь «{name}»?', {name: item.name})} size={16} disabled={busy} onclick={() => remove(item.name)} />
    </div>
  {/each}
</div>

<style>
  .shelf { flex-basis:100%; min-width:0; display:grid; gap:var(--sp-1); padding-block:var(--sp-2); }
  form, .entry { display:flex; align-items:center; gap:var(--sp-1); min-width:0; }
  input, button { flex:1; min-width:0; color:var(--text); padding:var(--sp-2); border-radius:var(--radius-s); }
  input { background:var(--plate); border:1px solid var(--card-line); font:inherit; }
  button { text-align:left; display:grid; gap:2px; }
  button:hover, button:focus-visible { background:var(--hover); }
  button:disabled { opacity:.6; }
  span { color:var(--text-2); }
  b, span { overflow-wrap:anywhere; }
</style>
