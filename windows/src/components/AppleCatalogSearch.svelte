<script lang="ts" module>
  // Serialize metadata searches across remounts; an obsolete queued search never starts.
  let catalogFlight = Promise.resolve()
</script>

<script lang="ts">
  import { serverApi } from '../lib/server-api'
  import { t } from '../lib/i18n.svelte'
  import { errorText, type Track } from '../lib/api'
  import { settings } from '../lib/settings.svelte'
  import { materializeFileList } from '../lib/apple-playlist-file'
  import { openAppleFile, openImport } from '../lib/import.svelte'
  import { offline } from '../lib/offline.svelte'
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import SourceIcon from './SourceIcon.svelte'

  type Kind = 'track' | 'album' | 'artist' | 'playlist'
  type Entry = { id: string; title: string; artist: string; url: string; }
  type Collection = {
    provider: string; source: string; title: string; owner: string; album: boolean; total: number; complete: boolean
    tracks: { id: string; title: string; artist: string; duration_ms: number }[]
  }
  let { query, artistId, provider = 'apple', source, storefront = 'us', autoKind }: {
    query?: string; artistId?: string; provider?: 'apple' | 'deezer'; source?: string; storefront?: string; autoKind?: Kind
  } = $props()
  const kinds = $derived(provider === 'deezer'
    ? { track: 'Треки', album: 'Альбомы', artist: 'Артисты', playlist: 'Плейлисты' }
    : { track: 'Треки', album: 'Альбомы', artist: 'Артисты' })
  let expanded = $state(false)
  let kind = $state<Kind>('track')
  let rows = $state<Entry[]>([])
  let heading = $state('')
  let status = $state('')
  let busy = $state(false)
  let rowScope = $state<string | null>(null)
  let revision = 0
  const profileScope = $derived(settings.verifiedProfileStamp())

  $effect(() => {
    void profileScope; void offline.on
    rowScope = null; rows = []; expanded = false; busy = false; status = ''
    return () => { ++revision }
  })
  // Use the page's category selector; debounce and serialize metadata search requests.
  $effect(() => {
    const next = autoKind, text = query?.trim(), online = !offline.on, stamp = profileScope
    if (!next || !text || !online || !stamp) return
    rows = []
    expanded = false
    status = ''
    const timer = setTimeout(() => load(next), 350)
    return () => { clearTimeout(timer); ++revision }
  })

  function load(next: Kind, id?: string) {
    if (offline.on || !profileScope) return
    const request = ++revision
    expanded = true
    busy = true
    kind = next
    heading = ''
    rows = []
    status = ''
    const stamp = settings.verifiedProfileStamp()
    catalogFlight = catalogFlight.then(async () => {
    if (request !== revision || offline.on || !stamp || stamp !== settings.verifiedProfileStamp()) {
      if (request === revision) busy = false
      return
    }
    try {
      const storefrontField = provider === 'apple' ? { storefront } : {}
      const body = id ? { id, kind: 'artist', ...storefrontField } : { query, kind: next, ...storefrontField }
      const result = await serverApi<{items?: Entry[]; item?: Entry & { albums: Entry[] } }>(
        'POST', provider === 'deezer' ? 'catalog/deezer' : 'catalog/itunes', body, stamp,
      )
      if (request !== revision || offline.on || stamp !== settings.verifiedProfileStamp()) return
      rows = [...new Map((result.items ?? result.item?.albums ?? []).map(row => [row.id, row])).values()]
      rowScope = stamp
      heading = result.item?.title ?? ''
      if (!rows.length) status = t('Ничего не нашлось')
    } catch (error) {
      if (request === revision && !offline.on && stamp === settings.verifiedProfileStamp()) status = errorText(error)
    } finally {
      if (request === revision) busy = false
    }
    })
  }

  function select(entry: Entry) {
    if (offline.on || busy || (!rowScope || rowScope !== settings.verifiedProfileStamp()) || !/^[0-9]{1,24}$/.test(entry.id)) return
    if (kind === 'artist') void load('album', entry.id)
    else if (provider === 'deezer') void importDeezer('https://www.deezer.com/' + kind + '/' + entry.id)
    else openImport('https://music.apple.com/' + storefront + '/' + (kind === 'track' ? 'song' : 'album') + '/-/' + entry.id)
  }
  async function importDeezer(url: string) {
    if (busy || offline.on) return
    const stamp = settings.verifiedProfileStamp()
    if (!stamp) return
    const request = ++revision
    busy = true
    status = ''
    try {
      const item = await serverApi<Collection>('POST', 'catalog/import', { url }, stamp)
      if (request !== revision || offline.on || stamp !== settings.verifiedProfileStamp()) return
      if (item.provider !== 'deezer' || item.source !== url || item.tracks.length > 2000 ||
          item.total < item.tracks.length || !item.title.trim() ||
          (item.complete && item.total !== item.tracks.length)) {
        throw new Error(t('Не удалось проверить ответ каталога'))
      }
      const rows: Track[] = item.tracks.map(row => {
        if (!/^[1-9][0-9]{0,18}$/.test(row.id) || !row.title.trim() || !row.artist.trim() ||
            !Number.isInteger(row.duration_ms) || row.duration_ms < 0) {
          throw new Error(t('Не удалось проверить ответ каталога'))
        }
        return { ref: 'catalog:deezer:' + row.id, title: row.title, artist: row.artist,
          duration_ms: row.duration_ms, artists: [], url: null, cover_url: null, album: null, explicit: false, available: false }
      })
      const normalized = await materializeFileList({ title: item.title, rows, provider: 'deezer' })
      if (request !== revision || offline.on || stamp !== settings.verifiedProfileStamp()) return
      Object.assign(normalized.head, { owner: item.owner, album: item.album, total: item.total, partial: !item.complete })
      openAppleFile(normalized, stamp)
    } catch (error) {
      if (request === revision && !offline.on && stamp === settings.verifiedProfileStamp()) status = errorText(error)
    } finally {
      if (request === revision) busy = false
    }
  }
</script>

<div class="catalog">
  {#if !profileScope && !autoKind}<p role="status">{t('catalog::Войди в Sonar, чтобы открыть каталог.')}</p>{/if}
  {#if source}
    <button class="btn press" disabled={offline.on || busy || !profileScope} onclick={() => source && importDeezer(source)}>{t('Проверить и перенести')}</button>
    {#if busy || status}<p role="status">{busy ? t('Загрузка…') : status}</p>{/if}
  {:else if !expanded && !autoKind}
    <button class="btn press" disabled={offline.on || !profileScope} onclick={() => load(artistId ? 'album' : 'track', artistId)}>
      {provider === 'deezer' ? 'Deezer' : 'Apple Music'}
    </button>
  {:else}
    {#if query && !autoKind}
      <div class="actions">
        {#each Object.entries(kinds) as [key, title]}
          <button class="btn press" aria-pressed={kind === key} disabled={busy} onclick={() => load(key as Kind)}>{t(title)}</button>
        {/each}
      </div>
    {/if}
    {#if heading}<strong>{heading}</strong>{#if autoKind === 'artist'}<button class="back press" onclick={() => load('artist')}>{t('Назад')}</button>{/if}{/if}
    {#if autoKind}<p class="catalog-note">{t('catalog::Каталог и импорт')} · {t('catalog::Без прямого воспроизведения')}</p>{/if}
    {#if !profileScope}<p role="status">{t('catalog::Войди в Sonar, чтобы открыть каталог.')}</p>
    {:else if busy || status || (autoKind && !expanded)}<p role="status">{busy || !expanded ? t('Загрузка…') : status}</p>{/if}
    <div class="results">
      {#each rows as row (row.id)}
        <button class="result press" disabled={offline.on || busy} title={row.title + ' · ' + t(kind === 'artist' ? 'Альбомы' : 'Проверить и перенести')} onclick={() => select(row)}>
          <span class="art"><Cover url={null} size={44} source={null} /></span>
          <span class="metadata"><strong>{row.title}</strong><small>{row.artist || (provider === 'deezer' ? 'Deezer' : 'Apple Music')}</small></span>
          <span class="action"><SourceIcon service={provider === 'deezer' ? 'deezer' : 'am'} size={16} plain />
            <Icon name={kind === 'artist' ? 'chevronRight' : 'download'} size={17} />
          </span>
        </button>
      {/each}
    </div>
  {/if}
</div>

<style>
  .catalog { display: grid; justify-items: start; gap: var(--sp-2); margin-block: var(--sp-3); min-width: 0; }
  .actions { display: flex; flex-wrap: wrap; gap: var(--sp-2); }
  .catalog-note { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); margin: 0; }
  .results { width: 100%; min-width: 0; display: flex; flex-direction: column; }
  .result { display: flex; align-items: center; gap: 12px; min-height: 56px; padding: 6px 10px; text-align: start; border-radius: var(--radius-m); min-width: 0; color: var(--text); }
  .result:hover:not(:disabled) { background: var(--hover); }
  .result:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
  .art { flex: none; }
  .metadata { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 3px; }
  .metadata strong, .metadata small { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .metadata strong { font-size: calc(14px * var(--fs, 1)); font-weight: 600; }
  .metadata small, .action { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); }
  .action { display: flex; gap: 10px; align-items: center; flex: none; }
  .result:disabled { opacity: .6; }
  .back { color: var(--text-2); padding: 4px 8px; border-radius: var(--radius-m); }
  .back:hover { background: var(--hover); }
</style>
