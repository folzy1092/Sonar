<script lang="ts">
  import { serverApi } from '../lib/server-api'
  import { t } from '../lib/i18n.svelte'
  import { errorText, type Track } from '../lib/api'
  import { settings } from '../lib/settings.svelte'
  import { materializeFileList } from '../lib/apple-playlist-file'
  import { openAppleFile, openImport } from '../lib/import.svelte'
  import { offline } from '../lib/offline.svelte'

  type Kind = 'track' | 'album' | 'artist' | 'playlist'
  type Entry = { id: string; title: string; artist: string; url: string }
  type Collection = {
    provider: string; source: string; title: string; owner: string; album: boolean; total: number; complete: boolean
    tracks: { id: string; title: string; artist: string; duration_ms: number }[]
  }
  let { query, artistId, provider = 'apple', source, storefront = 'us' }: {
    query?: string; artistId?: string; provider?: 'apple' | 'deezer'; source?: string; storefront?: string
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
  let revision = 0

  $effect(() => () => { ++revision })

  async function load(next: Kind, id?: string) {
    if (offline.on || busy) return
    const request = ++revision
    expanded = true
    busy = true
    kind = next
    heading = ''
    rows = []
    status = ''
    try {
      const storefrontField = provider === 'apple' ? { storefront } : {}
      const body = id ? { id, kind: 'artist', ...storefrontField } : { query, kind: next, ...storefrontField }
      const result = await serverApi<{items?: Entry[]; item?: Entry & { albums: Entry[] } }>(
        'POST', provider === 'deezer' ? 'catalog/deezer' : 'catalog/itunes', body,
      )
      if (request !== revision || offline.on) return
      rows = result.items ?? result.item?.albums ?? []
      heading = result.item?.title ?? ''
      if (!rows.length) status = t('Ничего не нашлось')
    } catch (error) {
      if (request === revision && !offline.on) status = errorText(error)
    } finally {
      if (request === revision) busy = false
    }
  }

  function select(entry: Entry) {
    if (!/^[0-9]{1,24}$/.test(entry.id)) return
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
      const item = await serverApi<Collection>('POST', 'catalog/import', { url })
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
      if (request === revision && !offline.on) status = errorText(error)
    } finally {
      if (request === revision) busy = false
    }
  }
</script>

<div class="catalog">
  {#if source}
    <button class="btn press" disabled={offline.on || busy} onclick={() => source && importDeezer(source)}>{t('Проверить и перенести')}</button>
    {#if busy || status}<p role="status">{busy ? t('Загрузка…') : status}</p>{/if}
  {:else if !expanded}
    <button class="btn press" disabled={offline.on} onclick={() => load(artistId ? 'album' : 'track', artistId)}>
      {provider === 'deezer' ? 'Deezer' : 'Apple Music'}
    </button>
  {:else}
    {#if query}
      <div class="actions">
        {#each Object.entries(kinds) as [key, title]}
          <button class="btn press" aria-pressed={kind === key} disabled={busy} onclick={() => load(key as Kind)}>{t(title)}</button>
        {/each}
      </div>
    {/if}
    {#if heading}<strong>{heading}</strong>{/if}
    {#if busy || status}<p role="status">{busy ? t('Загрузка…') : status}</p>{/if}
    {#each rows as row}
      <button class="btn row press" onclick={() => select(row)}>{row.title}{row.artist ? ' · ' + row.artist : ''}</button>
    {/each}
  {/if}
</div>

<style>
  .catalog { display: grid; justify-items: start; gap: .5rem; margin-block: .75rem; }
  .actions { display: flex; flex-wrap: wrap; gap: .5rem; }
  .row { text-align: start; max-width: 100%; }
</style>
