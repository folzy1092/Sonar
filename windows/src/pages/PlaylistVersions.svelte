<script lang="ts">
  import { onMount, tick } from 'svelte'
  import IconButton from '../components/IconButton.svelte'
  import { api, type PlaylistReview, type PlaylistVersion } from '../lib/api'
  import { tracksText } from '../lib/format'
  import { t, lang } from '../lib/i18n.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { importStamp } from '../lib/save-mine.svelte'
  import { library } from '../lib/library.svelte'
  import { removedTracks } from '../lib/removed-tracks.svelte'
  import './playlist-actions.css'

  let { id, onclose }: { id: string; onclose: () => void } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  let versions = $state<PlaylistVersion[]>([])
  let selected = $state('')
  let review = $state<PlaylistReview>()
  let confirm = $state(false)
  let limit = $state(60)
  let busy = $state(false)
  let message = $state('')
  let active = true
  const scope = importStamp()
  const valid = () => active && scope === importStamp()
  const changed = $derived(review && (review.name !== review.target || review.rows.some(r => r.before !== r.after || r.previous)))
  function label(kind: PlaylistVersion['kind']) {
    if (kind === 'conflict') return t('Конфликт синхронизации')
    if (kind === 'local') return t('До синхронизации')
    if (kind === 'undo') return t('До восстановления')
    return t('Сохранённая версия')
  }
  function back() {
    if (busy) return
    if (confirm) confirm = false
    else if (review) { review = undefined; message = '' }
    else return onclose()
    void focusBody()
  }
  async function focusBody() {
    await tick()
    if (!valid()) return
    const body = dialog.querySelector<HTMLElement>('.body')
    if (body) { body.scrollTop = 0; body.focus() }
  }
  async function run(action: () => Promise<void>) {
    if (busy || !valid()) return
    busy = true
    message = ''
    try { await action() }
    catch (e) {
      if (!valid()) return
      confirm = false
      if (String(e).includes('version_changed')) {
        review = undefined
        message = t('Состав изменился. Сравни версии ещё раз.')
      } else message = t('Не удалось выполнить операцию')
    } finally {
      if (valid()) { busy = false; void focusBody() }
    }
  }
  async function load(capture = false) {
    const list = await api.playlistVersions(id, capture, scope)
    if (valid()) versions = list
  }
  async function show(key: string) {
    const next = await api.reviewVersion(id, key, scope)
    if (valid()) { selected = key; limit = 60; review = next }
  }
  async function restore() {
    if (!review || !confirm) return
    await api.restoreVersion(id, selected, review.stamp, scope)
    if (!valid()) return
    confirm = false
    review = undefined
    await Promise.all([load(), library.refreshPlaylists(valid)])
  }
  onMount(() => {
    const modal = dialog
    const off = onImportScopeChange(() => { active = false; onclose() })
    modal.showModal()
    void run(() => load())
    return () => { active = false; off(); modal.close() }
  })
</script>

<dialog closedby="any" bind:this={dialog} class="playlist-dialog" aria-labelledby={uid}
  oncancel={e => { e.preventDefault(); back() }} onkeydown={e => e.stopPropagation()}>
  <header>
    <h2 id={uid}>{confirm ? t('Восстановить версию?') : t('Версии плейлиста')}</h2>
    <IconButton icon="x" label={t('Закрыть')} disabled={busy} onclick={onclose} />
  </header>
  <div class="body" tabindex="-1">
    {#if message}<p role="alert">{message}</p>{/if}
    {#if busy}<p role="status">{t('Загрузка…')}</p>{/if}
    {#if review}
      <p>{review.name === review.target ? review.name : review.name + ' → ' + review.target}</p>
      {#if confirm}
        <p>{t('Текущая версия останется на этом устройстве.')}</p>
      {:else}
        {#if !changed}<p>{t('Без изменений')}</p>{/if}
        {#each review.rows.slice(0,limit) as row (row.id)}
          <div class="row">
            <span>{row.title}
              {#if row.previous}<small>{row.previous} → {row.track}</small>{/if}
              {#if removedTracks.refs.has(row.track)}<small>{t('удалено — возможно, по жалобе правообладателя')}</small>{/if}
            </span>
            <span>{row.before === null ? t('Добавлено') : row.after === null ? t('Убрано') :
              row.before !== row.after ? t('Перемещено') : row.previous ? t('В выбранной версии') : t('Без изменений')}
              <small>{row.before === null ? '—' : row.before + 1} → {row.after === null ? '—' : row.after + 1}</small>
            </span>
          </div>
        {/each}
        {#if limit < review.rows.length}
          <button class="playlist-btn press" onclick={() => limit += 60}>{t('Показать ещё')}</button>
        {/if}
      {/if}
    {:else if !busy && !versions.length && !message}
      <p>{t('Сначала сохрани версию плейлиста.')}</p>
    {:else}
      {#each versions as item (item.id)}
        <div class="row">
          <span>{item.name}<small>{new Date(item.at).toLocaleString(lang())} · {tracksText(item.count)}</small></span>
          <button class="playlist-btn press" disabled={busy} onclick={() => run(() => show(item.id))}>{label(item.kind)}</button>
        </div>
      {/each}
    {/if}
  </div>
  <footer>
    {#if review}
      <button class="playlist-btn press" disabled={busy} onclick={back}>{t('Назад')}</button>
      {#if changed}
        <button class="playlist-btn primary press" disabled={busy}
          onclick={() => { if (confirm) void run(restore); else { confirm = true; void focusBody() } }}>{t('Восстановить версию')}</button>
      {/if}
    {:else}
      <button class="playlist-btn primary press" disabled={busy} onclick={() => run(() => load(true))}>{t('Сохранить версию')}</button>
    {/if}
  </footer>
</dialog>

<style>
  header, footer, .row { display:flex; align-items:center; gap:10px; justify-content:space-between }
  header, footer { padding:14px 20px }
  h2 { margin:0; font-size:calc(19px * var(--fs, 1)) }
  footer,.row { flex-wrap:wrap; border-top:1px solid var(--card-line) }
  .row { padding-block:10px }
  .row span:first-child { flex:1 1 50% }
  .row span:last-child { text-align:end }
  small { display:block; color:var(--text-2); margin-top:4px }
  button { white-space:normal; height:auto; min-height:38px; padding-block:6px }
  .body { min-height:0; overflow-y:auto; overscroll-behavior:contain; padding:4px 20px 12px }
</style>
