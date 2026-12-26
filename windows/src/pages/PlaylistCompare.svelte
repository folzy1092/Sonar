<script lang="ts">
  import { onMount } from 'svelte'
  import './playlist-actions.css'
  import Choice from '../components/settings/Choice.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import IconButton from '../components/IconButton.svelte'
  import SonarSelect from '../components/SonarSelect.svelte'
  import { api, errorText } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { tracksText, durationText } from '../lib/format'
  import { IMPORT_PAGE, importPage } from '../lib/import'
  import { importScopeEpoch, onImportScopeChange } from '../lib/import-scope'
  import { library } from '../lib/library.svelte'
  import { myQuotasOn, mySubscription, quotaTestNote, testFreeOn } from '../lib/my-subscription.svelte'
  import { compareLists, sameComparison, FREE_ROWS, type Comparison, type CompareSource, type Selection } from '../lib/playlist-compare'
  import { freeName, NAME_MAX } from '../lib/playlist-copy'
  import { importStamp } from '../lib/save-mine.svelte'
  import { canCreatePlaylist, FREE_LIMITS } from '../lib/subscription'
  import { toast } from '../lib/toast.svelte'
  import { router } from '../app/router.svelte'
  import { formatTime } from '../player/player.svelte'

  let { first, onclose }: { first: string; onclose: () => void } = $props()
  const uid = $props.id()
  const epoch = importScopeEpoch()
  const stamp = importStamp()
  const current = () => epoch === importScopeEpoch() && stamp === importStamp()
  let revision = 0
  let dialog: HTMLDialogElement
  let second = $state('')
  let pair = $state.raw<Comparison>()
  let selection = $state<Selection>('common')
  let repeats = $state(false)
  let name = $state('')
  let saving = $state(false)
  let notice = $state('')
  let offset = $state(0)

  const options = $derived([
    ...library.playlists.filter(p => p.id !== first && !p.hidden).map(p => ({
      id: p.id, label: p.name, hint: tracksText(p.track_count),
    })),
    ...(first === 'favorites' ? [] : [{ id: 'favorites', label: t('Любимые') }]),
  ])
  const missing = $derived(!!second && !options.some(option => option.id === second))
  const limited = $derived(myQuotasOn())
  const result = $derived(pair && compareLists(pair, repeats, limited))
  const tracks = $derived(result?.rows[selection] ?? [])
  const page = $derived(importPage(tracks.length, offset))
  const names = $derived(library.playlists.map(p => p.name))
  const suggested = $derived(pair ? freeName(pair[0].name + ' + ' + pair[1].name, names) : '')
  const outputName = $derived(name.trim() || suggested)
  const reason = $derived.by(() => {
    if (!stamp || !current()) return t('Аккаунт изменился. Начни перенос заново.')
    if (missing) return t('Плейлист не найден')
    if (!tracks.length) return t('В этой группе нет треков')
    if (!canCreatePlaylist(names.length, mySubscription(), limited)) {
      return testFreeOn()
        ? t('Режим тестирования Free: без Sonar Deep до {n} своих плейлистов', { n: FREE_LIMITS.playlists }) + ' ' + quotaTestNote()
        : t('Без Sonar Deep до {n} своих плейлистов', { n: FREE_LIMITS.playlists })
    }
    if (limited && tracks.length > FREE_ROWS) return t('В новый плейлист помещается до {n} треков', { n: FREE_ROWS })
    return ''
  })

  function choose(group: Selection, keep = repeats) {
    selection = group
    repeats = keep
    offset = 0
    notice = ''
  }

  async function source(id: string): Promise<CompareSource> {
    if (id === 'favorites') return { id, name: t('Любимые'), tracks: await api.favorites() }
    const p = await api.playlist(id)
    if (!p || p.id !== id || !p.tracks) throw new Error(t('Плейлист не найден'))
    return { id, name: p.name, tracks: p.tracks }
  }

  function read(): Promise<Comparison> {
    if (!stamp || !current()) throw new Error(t('Аккаунт изменился. Начни перенос заново.'))
    return Promise.all([source(first), source(second)])
  }

  async function load(id: string) {
    const ticket = ++revision
    second = id
    pair = undefined
    choose('common')
    try {
      const data = await read()
      if (ticket === revision && current()) pair = data
    } catch (error) {
      if (ticket === revision && current()) notice = errorText(error, 'list')
    }
  }

  async function save() {
    if (!pair || saving || reason || !outputName) return
    const ticket = revision
    const limit = limited
    const title = outputName
    saving = true
    notice = ''
    try {
      const fresh = await read()
      if (ticket !== revision || !current()) return
      if (limit !== myQuotasOn() || !sameComparison(pair, fresh)) {
        pair = fresh
        offset = 0
        notice = t('Состав изменился. Проверь обновлённый список перед созданием.')
        return
      }
      if (reason || !library.roomForPlaylist()) return
      const rows = compareLists(fresh, repeats, limit).rows[selection]
      const created = await api.createPlaylist(title, rows, stamp)
      if (!current()) return
      await library.refreshPlaylists(current)
      if (ticket !== revision || !current()) return
      onclose()
      toast.show(t('Плейлист «{name}» теперь в медиатеке', { name: created.name }), 4000,
        { label: t('Открыть'), run: () => current() && router.go('playlist', created.id) })
    } catch (error) {
      if (ticket === revision && current()) notice = errorText(error, 'list')
    } finally {
      saving = false
    }
  }

  onMount(() => {
    const modal = dialog
    const stop = onImportScopeChange(onclose)
    modal.showModal()
    if (options.length) void load(options[0].id)
    return () => {
      revision++
      stop()
      modal.close()
    }
  })
</script>

<dialog bind:this={dialog} aria-labelledby={uid}
  oncancel={event => { event.preventDefault(); if (!saving) onclose() }}
  onkeydown={event => { event.stopPropagation() }}>
  <header>
    <h2 id={uid}>{t('Сравнить плейлисты')}</h2>
    <IconButton icon="x" label={t('Закрыть')} disabled={saving} onclick={onclose} />
  </header>
  <div class="body">
    {#if !options.length && !second}
      <p>{t('Для сравнения с Любимыми нужен ещё один плейлист')}</p>
    {:else}
      <div class="source">{t('Первый плейлист')} <b>{pair?.[0].name ?? (first === 'favorites' ? t('Любимые') : library.playlists.find(p => p.id === first)?.name)}</b></div>
      {#if options.length > 1 || (missing && options.length)}
        <SonarSelect label={t('Второй плейлист')} value={second} display={missing ? t('Плейлист не найден') : undefined} {options} disabled={saving} onchange={load} />
      {:else}
        <div class="source">{t('Второй плейлист')} <b>{pair?.[1].name ?? options[0]?.label}</b></div>
      {/if}
      {#if result}
        <Choice wide fill title={t('Что сохранить')} value={selection} onchange={choose}
          hint={t('Совпадают только одинаковые записи в одном сервисе. Разные версии остаются отдельно.')}
          options={[
            {id: 'common', label: t('Общие треки') + ' · ' + result.rows.common.length, disabled: saving},
            {id: 'first', label: t('Только в первом') + ' · ' + result.rows.first.length, disabled: saving},
            {id: 'second', label: t('Только во втором') + ' · ' + result.rows.second.length, disabled: saving},
            {id: 'both', label: t('Оба целиком') + ' · ' + result.rows.both.length, disabled: saving},
          ]} />
        <Switch title={t('Сохранить повторы')} on={repeats} disabled={saving}
          hint={repeats ? (selection === 'common' ? t('Берём все вхождения из первого плейлиста.') : t('Каждое вхождение останется на своём месте.')) : t('Оставляем первое вхождение каждой версии.')}
          onchange={keep => choose(selection, keep)} />
        {#if result.excluded}<p>{t('За лимитом этого плейлиста')} · {tracksText(result.excluded)}</p>{/if}
        {#if tracks.length}
          <div class="summary" aria-live="polite">
            {tracksText(tracks.length)} · {durationText(tracks.reduce((total, row) => total + row.duration_ms, 0))}
          </div>
          {#if tracks.length > IMPORT_PAGE}
            <div class="paging">
              <button class="playlist-btn ghost press" disabled={!page.start} onclick={() => offset = page.start - IMPORT_PAGE}>{t('Назад')}</button>
              <small aria-live="polite">{t('{first}–{last} из {total}', { first:page.start + 1, last:page.end, total:page.total })}</small>
              <button class="playlist-btn ghost press" disabled={page.end >= page.total} onclick={() => offset = page.end}>{t('Дальше')}</button>
            </div>
          {/if}
          <ol start={page.start + 1}>
            {#each tracks.slice(page.start, page.end) as row, i}
              <li>
                <span aria-hidden="true">{page.start + i + 1}</span>
                <Cover url={row.cover_url} size={36} source={row.ref} />
                <div><b>{row.title}</b><small>{row.artist}{#if !row.available} · {t('Этот трек недоступен')}{/if}</small></div>
                <span>{formatTime(row.duration_ms)}</span>
              </li>
            {/each}
          </ol>
        {/if}
      {:else if notice}
        <p role="alert">{notice}</p>
        <button class="playlist-btn press" onclick={() => load(second)}>{t('Повторить')}</button>
      {:else}
        <p role="status">{t('Читаю список треков…')}</p>
      {/if}
    {/if}
  </div>
  {#if pair}
    <footer>
      {#if notice || reason}<p role="status">{notice || reason}</p>{/if}
      <form onsubmit={event => { event.preventDefault(); void save() }}>
        <input class="playlist-name" placeholder={suggested} maxlength={NAME_MAX} bind:value={name} spellcheck="false" aria-label={t('Название плейлиста')} disabled={saving} />
        <button type="submit" class="playlist-btn primary press" disabled={!!reason || saving}>
          <Icon name="playlistAdd" size={16} />{t('Создать плейлист')}
        </button>
      </form>
      {#if saving}<span role="status">{t('Сохраняю…')}</span>{/if}
    </footer>
  {/if}
</dialog>

<style>
  dialog {
    padding: 0; width: min(680px, 100vw - 24px); max-height: min(90vh, 860px);
    color: var(--text); background: var(--surface-1); border: 1px solid var(--card-line);
    border-radius: var(--radius-l); box-shadow: 0 24px 60px rgb(0 0 0 / 45%);
    font-size: calc(14px * var(--fs, 1)); overflow-wrap: anywhere;
  }
  dialog[open] { display: flex; flex-direction: column; overflow: hidden }
  dialog::backdrop { background: rgb(0 0 0 / 54%) }
  header, .source, .paging, form, li { display: flex; align-items: center; gap: 10px; justify-content: space-between }
  header { padding: 14px 20px 8px }
  h2 { margin: 0; font-size: calc(19px * var(--fs, 1)) }
  .body { min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding: 4px 20px 14px }
  .body :global(.seg button) { white-space: normal; max-width: 100%; min-height: 32px; height: auto; padding-block: 5px }
  .source, .summary { padding: 8px 0; color: var(--text-2) }
  .source { flex-wrap: wrap }
  .source b { color: var(--text) }
  .summary { border-top: 1px solid var(--card-line) }
  .paging, form { flex-wrap: wrap }
  ol { padding: 0; margin: 0 }
  li { padding: 5px 0; color: var(--text-2); font-variant-numeric: tabular-nums }
  li div { flex: 1; min-width: 0 }
  li b, li small { display: block }
  li b { color: var(--text); font-weight: 600 }
  li span:first-child { min-width: 2ch; text-align: right }
  footer { padding: 12px 20px 16px; border-top: 1px solid var(--card-line) }
  p { margin: 0 0 10px }
  form .playlist-name { flex: 1 1 180px }
  form .playlist-btn { min-height: 38px; height: auto; padding-block: 6px; white-space: normal; max-width: 100% }
  @media (max-height: 480px) {
    dialog[open] { display: block; overflow-y: auto }
    .body { overflow: visible }
  }
</style>
