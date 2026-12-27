<script lang="ts">
  import { onMount, tick } from 'svelte'
  import IconButton from '../components/IconButton.svelte'
  import { api, errorText, type ImportBatch } from '../lib/api'
  import { tracksText } from '../lib/format'
  import { t, lang } from '../lib/i18n.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { importStamp } from '../lib/save-mine.svelte'
  import { library } from '../lib/library.svelte'
  import './playlist-actions.css'

  let { id, onclose, onundo }: { id:string; onclose:()=>void; onundo?:()=>void } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  let batches = $state<ImportBatch[]>([])
  let selected = $state<ImportBatch>()
  let conflicts = $state<string[]>([])
  let busy = $state(false)
  let loaded = $state(false)
  let message = $state('')
  let active = true
  let changed = false
  const stamp = importStamp()
  const current = () => active && stamp === importStamp()
  function close() {
    if (busy) return
    if (changed) onundo?.()
    onclose()
  }
  async function load() {
    try {
      const list = await api.importBatches(id,stamp)
      if (current()) batches = list
    } catch (e) {
      if (current()) message = errorText(e)
    } finally {
      if (current()) loaded = true
    }
  }
  async function choose(item?: ImportBatch) {
    selected = item
    message = ''
    conflicts = []
    await tick()
    dialog?.querySelector<HTMLButtonElement>('.body button')?.focus()
  }
  async function undo() {
    if (!selected || busy || !current()) return
    const batch = selected.id
    busy = true
    try {
      const result = await api.importUndo(id,batch,stamp)
      if (!current()) return
      changed = true
      batches = batches.filter(item => item.id !== batch)
      selected = undefined
      conflicts = result.conflicts
      message = conflicts.length ? t('В плейлисте есть ручные правки') : t('Импорт отменён')
      try { await library.refreshPlaylists(current) }
      catch (e) { if (current()) message += ' · ' + errorText(e) }
    } catch (e) {
      if (current()) message = t('Не удалось отменить импорт')
    } finally {
      if (current()) busy = false
    }
  }
  onMount(() => {
    const modal = dialog
    const off = onImportScopeChange(() => { active = false; onclose() })
    modal.showModal()
    void load()
    return () => { active = false; off(); modal.close() }
  })
</script>

<dialog closedby="any" bind:this={dialog} class="playlist-dialog" aria-labelledby={uid}
  oncancel={event => { event.preventDefault(); if (!busy && selected) void choose(); else close() }}
  onkeydown={event => event.stopPropagation()}>
  <header>
    <h2 id={uid}>{selected ? t('Отменить импорт?') : t('История импорта')}</h2>
    <IconButton icon="x" label={t('Закрыть')} disabled={busy} onclick={close} />
  </header>
  <div class="body">
    {#if message}<p role="status">{message}</p>{/if}
    {#if conflicts.length}
      <p>{t('Проверь изменённые песни. Мы оставили их в плейлисте.')}</p>
      <ul>{#each conflicts as song}<li>{song}</li>{/each}</ul>
    {/if}
    {#if selected}
      <p>{new Date(selected.at).toLocaleString(lang())} · {tracksText(selected.count)}</p>
      <p>{t('Из плейлиста исчезнут только песни из этого импорта.')}</p>
      <div class="actions">
        <button class="playlist-btn press" disabled={busy} onclick={() => choose()}>{t('Назад')}</button>
        <button class="playlist-btn press" disabled={busy} onclick={undo}>{t('Отменить импорт')}</button>
      </div>
    {:else if !loaded}
      <p role="status">{t('Загрузка…')}</p>
    {:else if !message && !batches.length}
      <p>{t('Импортов пока нет')}</p>
    {:else}
      {#each batches as item (item.id)}
        <div class="actions">
          <span>{new Date(item.at).toLocaleString(lang())} · {tracksText(item.count)}</span>
          <button class="playlist-btn ghost press" disabled={busy} onclick={() => choose(item)}>{t('Отменить импорт')}</button>
        </div>
      {/each}
    {/if}
  </div>
</dialog>

<style>
  header, .actions { display:flex; align-items:center; gap:10px; justify-content:space-between }
  header { padding:14px 20px 8px }
  h2 { margin:0; font-size:calc(19px * var(--fs, 1)) }
  .actions { flex-wrap:wrap; padding-block:8px; border-top:1px solid var(--card-line) }
  .actions button { white-space:normal; height:auto; min-height:36px; padding-block:6px }
  .body { min-height:0; overflow-y:auto; overscroll-behavior:contain; padding:4px 20px 14px }
</style>
