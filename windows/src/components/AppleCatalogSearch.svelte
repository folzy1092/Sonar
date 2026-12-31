<script lang="ts">
  import { serverApi } from '../lib/server-api'
  import { t } from '../lib/i18n.svelte'
  import { errorText } from '../lib/api'
  import { openImport } from '../lib/import.svelte'
  import { offline } from '../lib/offline.svelte'

  type Kind = 'track' | 'album' | 'artist'
  type Entry = { id: string; title: string; artist: string; url: string }
  const kinds = { track: 'Треки', album: 'Альбомы', artist: 'Артисты' } as const
  let { query, artistId, storefront = 'us' }: { query?: string; artistId?: string; storefront?: string } = $props()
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
      const body = id ? { id, kind: 'artist', storefront } : { query, kind: next, storefront }
      const result = await serverApi<{items?: Entry[]; item?: Entry & { albums: Entry[] } }>('POST', 'catalog/itunes', body)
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
    else openImport('https://music.apple.com/' + storefront + '/' + (kind === 'track' ? 'song' : 'album') + '/-/' + entry.id)
  }
</script>

<div class="catalog">
  {#if !expanded}
    <button class="btn press" disabled={offline.on} onclick={() => load(artistId ? 'album' : 'track', artistId)}>Apple Music</button>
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
