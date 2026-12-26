<script lang="ts" module>
  // последний открытый из поиска код ссылки на плейлист — живёт дольше страницы поиска
  let saved: { key: string; items: SearchItems; local: Track[]; jobs: SearchRequest[]; tab: string; top: number; artist: string | null; picks: string[] } | null = null
  let openedListCode: string | null = null
</script>

<script lang="ts">
  import { tick, type Snippet } from 'svelte'
  import Shelf from '../components/Shelf.svelte'
  import { cascade } from '../lib/cascade'
  import { indicator } from '../lib/indicator'
  import EmptyState from '../components/EmptyState.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import Tile from '../components/Tile.svelte'
  import { compact, tracksText } from '../lib/format'
  import { openRef } from '../app/router.svelte'
  import { search } from '../app/search.svelte'
  import { router } from '../app/router.svelte'
  import { settingsPanel } from './settings-section.svelte'
  import { api, errorText, looksLikeLink, rawError, type SearchItems, type Track } from '../lib/api'
  import SearchLink from './SearchLink.svelte'
  import { listShareCode } from '../lib/list-share'
  import { player } from '../player/player.svelte'
  import { playStation } from '../player/autoplay.svelte'
  import { settings } from '../lib/settings.svelte'
  import { searchHistory } from '../lib/search-history.svelte'
  import { t, tn } from '../lib/i18n.svelte'
  import { byId, serviceOf } from '../lib/services'
  import SonarSelect from '../components/SonarSelect.svelte'
  import { recordingGroups, searchOrder, upgradeCandidates } from '../lib/unified-search'
  import { account } from '../lib/account.svelte'
  import { paged, requests, appendUnique, readPage, emptyItems, withTimeout, type SearchRequest } from '../lib/search-pages'
  import { offline } from '../lib/offline.svelte'
  import { searchOffline } from '../lib/offline-core'

  /** Сколько файлов с компьютера показать в поиске. */
  const LOCAL_LIMIT = 20
  /** Сколько треков показать в офлайн-поиске (docs/OFFLINE.md §8.3). */
  const OFFLINE_LIMIT = 100
  const tabs = ['Все', 'Треки', 'Артисты', 'Альбомы', 'Плейлисты'] as const
  let tab = $state<(typeof tabs)[number]>('Все')
  const artistLookup = $derived(search.query === search.artistQuery)
  $effect(() => {
    if (artistLookup) tab = 'Артисты'
    else if (search.artistQuery !== null) search.artistQuery = null
  })
  /** Какая вкладка на деле: в офлайне вкладок нет — только треки целиком. */
  const view = $derived(offline.on ? 'Треки' : tab)
  const sourceName = $derived(search.source === 'all' ? t('подключённых сервисах') : t(byId(search.source)?.nameIn ?? 'Яндекс Музыке'))

  const categories = { Треки: 'tracks', Артисты: 'artists', Альбомы: 'albums', Плейлисты: 'playlists' } as const
  const kind = $derived(view === 'Все' ? null : categories[view])
  let more = $state.raw<SearchItems>(emptyItems())
  let picks = $state.raw<string[]>([])
  const priority = $derived(searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')))
  const groups = $derived(search.source === 'all' && !offline.on
    ? recordingGroups(more.tracks, priority) : more.tracks.map(track => [track]))
  const results = $derived(groups.map(group => group.find(track => picks.includes(track.ref)) ?? group[0]))

  function choose(group: Track[], ref: string) {
    picks = [...picks.filter(pick => !group.some(track => track.ref === pick)), ref]
  }
  let localHits = $state.raw<Track[]>([])
  let jobs = $state<SearchRequest[]>([])
  const visible = $derived(jobs.filter(job => !kind || job.kind === kind || (kind !== 'tracks' && job.kind === 'more')))
  const failed = $derived(visible.filter(job => job.error && (!job.disconnected || search.source !== 'all' || visible.every(j => j.disconnected))))
  const next = $derived(visible.filter(job => paged(job.src) && job.cursor !== null && !job.error))
  const labels = { tracks: 'Треки', artists: 'Артисты', albums: 'Альбомы', playlists: 'Плейлисты' }
  const empty = $derived(!results.length && !localHits.length && !more.artists.length && !more.albums.length && !more.playlists.length)
  let loading = $state(false)
  let seq = 0
  let departure: { artist: string; top: number } | null = null

  function openArtist(artist: SearchItems['artists'][number]) {
    departure = { artist: artist.ref, top: chips?.closest('.scroll')?.scrollTop ?? 0 }
    searchHistory.add({ kind: 'artist', query: search.query, ref: artist.ref, title: artist.name, cover_url: artist.avatar_url })
    openRef(artist.ref)
  }

  let chips: HTMLDivElement | undefined = $state()
  let historyTimer: ReturnType<typeof setTimeout> | undefined

  /** Трек из поиска: с «Авто похожими» — как в SoundCloud, он и следом похожие на него;
   *  без них — весь список результатов с этого трека. */
  function playTrack(i: number) {
    const t = results[i]
    if (t) searchHistory.add({ kind: 'track', query: search.query, ref: t.ref, title: t.title, subtitle: t.artist, cover_url: t.cover_url })
    if (settings.get('general.similar_autoplay')) void playStation(results[i])
    else void player.playList(results, i, 'search')
  }

  /** Вставили ссылку — вместо поиска карточка того, что за ней (SearchLink). */
  // в офлайне ссылку не открыть — ищем её текст среди своего, как обычный запрос
  // ссылка Sonar на плейлист / альбом — сразу на его страницу (один раз на код: «Назад» сюда не уводит снова)
  const listCode = $derived(artistLookup ? null : listShareCode(search.query))
  $effect(() => {
    if (!listCode) {
      openedListCode = null
      return
    }
    if (listCode === openedListCode) return
    openedListCode = listCode
    router.go('shared', listCode)
  })
  const link = $derived(!artistLookup && !offline.on && !listCode && looksLikeLink(search.query) ? search.query.trim() : null)

  const identity = $derived(JSON.stringify([search.query.trim(), search.source, account.sessionGeneration, offline.on, artistLookup]))
  $effect(() => {
    const key = identity
    const q = search.query.trim()
    const src = search.source
    const off = offline.on
    const my = ++seq
    const cached = saved?.key === key ? saved : null
    saved = null
    picks = cached?.picks ?? []
    jobs = []
    localHits = []
    more = emptyItems()
    loading = false
    if (!q || link || listCode) return
    const current = () => my === seq && identity === key
    const scroller = chips?.closest('.scroll')
    if (cached) {
      more = cached.items
      jobs = cached.jobs
      localHits = cached.local
      tab = cached.tab as typeof tabs[number]
      void tick().then(() => {
        if (!current() || !scroller) return
        scroller.scrollTop = cached.top
        if (cached.artist) {
          const tile = scroller.querySelector<HTMLButtonElement>(`[data-result-ref="${CSS.escape(cached.artist)}"]`)
          tile?.focus({ preventScroll: true })
        }
      })
    }
    loading = !cached
    const timer = setTimeout(async () => {
      if (!current() || cached) return
      if (off) {
        try {
          const hits = searchOffline(await offline.pool(), q, OFFLINE_LIMIT)
          if (current()) more = { ...emptyItems(), tracks: hits }
        } catch { /* локальная база пока недоступна */ }
        if (current()) loading = false
        return
      }
      void api.localSearch(q, LOCAL_LIMIT).then(hits => { if (current()) localHits = hits }).catch(() => {})
      const order = src === 'all' ? searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')) : [src]
      jobs = requests(order)
      await Promise.all(jobs.map(job => fetchPage(job)))
      if (!current()) return
      loading = false
      const preferred = byId(settings.get('search.preferred'))?.id
      if (src !== 'all' || !preferred || !jobs.some(job => job.src === preferred && job.kind === 'tracks' && !job.error)) return
      const candidates = upgradeCandidates(results, preferred)
      if (!candidates.length) return
      const twins = await api.preferredTwins(candidates, preferred).catch(() => null)
      if (!current() || !twins) return
      const exact = candidates.flatMap(row => {
        const twin = twins[row.ref]
        return twin && recordingGroups([row, twin], order).length === 1 ? [twin] : []
      })
      if (exact.length) more = { ...more, tracks: appendUnique(more.tracks, exact) }
    }, 350)
    return () => {
      ++seq
      clearTimeout(timer)
      clearTimeout(historyTimer)
      historyTimer = undefined
      if (!off && !loading && jobs.length && !jobs.some(job => job.busy) && identity === key)
        saved = { key, picks, items: more, local: localHits, jobs: $state.snapshot(jobs), tab, artist: departure?.artist ?? null, top: departure?.top ?? scroller?.scrollTop ?? 0 }
    }
  })

  async function fetchPage(job: SearchRequest) {
    if (job.busy || job.cursor === null || offline.on || !jobs.includes(job)) return
    const key = identity, my = seq, q = search.query.trim()
    const current = () => key === identity && my === seq && !offline.on
    const { kind, src, cursor } = job
    job.busy = true
    job.error = ''
    job.disconnected = false
    try {
      let incoming: SearchItems
      let cursorAfter: number | null = null
      if (paged(src) && kind !== 'more') {
        const page = await readPage(kind, cursor, offset => {
          if (!current()) throw new Error('cancelled')
          return withTimeout(api.searchPage(q, src, kind, offset))
        })
        cursorAfter = page.nextCursor
        incoming = page.items
      } else if (kind === 'tracks') {
        incoming = { ...emptyItems(), tracks: await withTimeout(api.search(q, src)) }
      } else {
        incoming = { ...emptyItems(), ...await withTimeout(api.searchMore(q, src)) }
      }
      if (!current()) return
      job.cursor = cursorAfter
      const artists = appendUnique(more.artists, incoming.artists)
      if (!more.artists.length) {
        const exact = q.toLowerCase()
        artists.sort((a, b) => Number(b.name.toLowerCase() === exact) - Number(a.name.toLowerCase() === exact))
      }
      more = {
        tracks: appendUnique(more.tracks, incoming.tracks),
        artists,
        albums: appendUnique(more.albums, incoming.albums),
        playlists: appendUnique(more.playlists, incoming.playlists),
      }
      if (!historyTimer && cursor === 0 && !empty)
        historyTimer = setTimeout(() => { if (current()) searchHistory.add({ kind: 'query', query: q }) }, 1200)
    } catch (e) {
      if (current()) {
        job.error = errorText(e)
        job.disconnected = rawError(e).includes('не подключ')
      }
    } finally {
      if (current()) job.busy = false
    }
  }

  function nearEnd(node: HTMLElement) {
    const observer = new IntersectionObserver(([entry]) => {
      if (!entry.isIntersecting || !kind || !more[kind].length) return
      for (const job of next) if (job.cursor !== 0) void fetchPage(job)
    })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }

  function playLocal(i: number) {
    void player.playList(localHits, i, 'search')
  }

  function openServices() {
    settingsPanel.show('services')
  }
</script>

{#snippet localBlock(short: boolean)}
  {#if localHits.length}
    <h2>{t('На этом компьютере')} {#if short && localHits.length > 3}<button class="more" onclick={() => (tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list">
      {#each short ? localHits.slice(0, 3) : localHits as lt, i (lt.ref)}
        <TrackRow track={lt} onplay={() => playLocal(i)} />
      {/each}
    </div>
  {/if}
{/snippet}

{#if !link && !offline.on}
  <div class="chips" bind:this={chips} use:indicator={{ key: tab, kind: 'pill' }}>
    {#each tabs as tb (tb)}
      <button class="chip" class:on={tab === tb} onclick={() => (tab = tb)}>{t(tb)}</button>
    {/each}
  </div>
{/if}

{#each failed as job}
  <p class="degraded" role="status">
    {byId(job.src)?.name} · {job.kind === 'more' ? t('Артисты') + ', ' + t('Альбомы') + ', ' + t('Плейлисты') : t(labels[job.kind])}
    · {job.error}
    {#if job.disconnected}<button class="chip" onclick={openServices}>{t('Открыть «Сервисы»')}</button>
    {:else}<button class="chip" onclick={() => fetchPage(job)}>{t('Повторить')}</button>{/if}
  </p>
{/each}

{#if link}
  <SearchLink url={link} />
{:else if offline.on && (!search.query.trim() || (!loading && !results.length))}
  <EmptyState
    icon="wifiOff"
    title={search.query.trim() ? t('Ничего не нашлось') : t('Офлайн-режим')}
    text={t('В офлайне ищем только среди скачанного и локального.')}
  />
{:else if !search.query.trim()}
  <EmptyState icon="search" title={t('Что включить?')} text={t('Ищи треки в SoundCloud и Яндекс Музыке — или вставь ссылку на трек, альбом или плейлист.')} />
{:else if loading && empty}
  <div class="skeleton" aria-label={t('Ищу…')}>
    {#each { length: 6 } as _, i (i)}<div class="sk"></div>{/each}
  </div>
{:else if empty && !failed.length && !next.length}
  <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('По запросу «{query}» в {source} пусто.', { query: search.query.trim(), source: sourceName })} />
{:else}
  {@const all = view === 'Все'}
  {#key view}<div class="tab-in">
  {#if all || view === 'Треки'}{@render localBlock(all)}{/if}
  {#if (all || view === 'Треки') && results.length}
    <h2>{t('Треки')} {#if all && (results.length > 5 || next.some(job => job.kind === 'tracks' && job.cursor !== 0))}<button class="more" onclick={() => (tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list">
      {#each all ? results.slice(0, 5) : results as track, i (groups[i][0].ref)}
        {@const group = groups[i]}
        <TrackRow {track} index={i} onplay={() => playTrack(i)} />
        {#if group.length > 1}
          <div class="variants">
            <SonarSelect label={group.length + ' ' + tn(group.length, ['источник', 'источника', 'источников'])}
              value={track.ref} options={group.map(row => ({ id: row.ref, label: t(byId(serviceOf(row.ref))?.name ?? row.ref) }))}
              onchange={(ref) => choose(group, ref)} />
          </div>
        {/if}
      {/each}
    </div>
  {/if}
  {#if (all || view === 'Артисты') && more.artists.length}
    <h2>{t('Артисты')} {#if all}<button class="more" onclick={() => (tab = 'Артисты')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, artistsTiles)}
  {/if}
  {#if (all || view === 'Альбомы') && more.albums.length}
    <h2>{t('Альбомы')} {#if all}<button class="more" onclick={() => (tab = 'Альбомы')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, albumsTiles)}
  {/if}
  {#if (all || view === 'Плейлисты') && more.playlists.length}
    <h2>{t('Плейлисты')} {#if all}<button class="more" onclick={() => (tab = 'Плейлисты')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, playlistsTiles)}
  {/if}
  {#if !all && !failed.length && !next.length && !loading && ((view === 'Треки' && !results.length && !localHits.length) || (view === 'Артисты' && !more.artists.length) || (view === 'Альбомы' && !more.albums.length) || (view === 'Плейлисты' && !more.playlists.length))}
    <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('{what} по запросу «{query}» не нашлись.', { what: t(view), query: search.query.trim() })} />
  {/if}
  {#if !offline.on && next.length && (!all || empty || next.some(job => job.kind !== 'more' && !more[job.kind].length))}
    <div class="degraded" use:nearEnd>
      {#each next as job (job.src + job.kind)}
        {#if job.kind !== 'more' && (!all || !more[job.kind].length) && (job.cursor !== 0 || !loading)}
          <button class="chip" disabled={job.busy} onclick={() => fetchPage(job)}>
            {[job.busy ? t('Ищу…') : t('Показать ещё'), search.source === 'all' && byId(job.src)?.name, all && t(labels[job.kind])].filter(Boolean).join(' · ')}
          </button>
        {/if}
      {/each}
    </div>
  {:else if !all && !offline.on && !loading && !failed.length && kind && more[kind].length}
    <p class="degraded" role="status">{t('Больше результатов нет')}</p>
  {/if}
  </div>{/key}
{/if}

<!-- «Все»: ряд — полка со стрелками (общая логика стрелок, Shelf); вкладка раздела — сетка -->
{#snippet rowOrGrid(all: boolean, items: Snippet)}
  {#if all}
    <Shelf key={more}>{@render items()}</Shelf>
  {:else}
    <div class="grid" use:cascade={more}>{@render items()}</div>
  {/if}
{/snippet}

{#snippet artistsTiles()}
  {#each (view === 'Все' ? more.artists.slice(0, 6) : more.artists) as a (a.ref)}
    <Tile
      title={a.name}
      subtitle={a.followers != null ? t('{n} подп.', { n: compact(a.followers) }) : undefined}
      image={a.avatar_url}
      icon="user"
      round
      resultRef={a.ref}
      onclick={() => openArtist(a)}
    />
  {/each}
{/snippet}

{#snippet albumsTiles()}
  {#each (view === 'Все' ? more.albums.slice(0, 6) : more.albums) as a (a.ref)}
    <Tile title={a.title} subtitle={a.artist} meta={a.year ? String(a.year) : undefined} image={a.cover_url} icon="disc" onclick={() => (searchHistory.add({ kind: 'album', query: search.query, ref: a.ref, title: a.title, subtitle: a.artist, cover_url: a.cover_url }), openRef(a.ref))} />
  {/each}
{/snippet}

{#snippet playlistsTiles()}
  {#each (view === 'Все' ? more.playlists.slice(0, 6) : more.playlists) as p (p.ref)}
    <Tile title={p.title} subtitle={p.owner} meta={p.track_count ? tracksText(p.track_count) : undefined} image={p.cover_url} onclick={() => (searchHistory.add({ kind: 'playlist', query: search.query, ref: p.ref, title: p.title, subtitle: p.owner, cover_url: p.cover_url }), openRef(p.ref))} />
  {/each}
{/snippet}

<style>
  .chips {
    display: flex;
    gap: 8px;
  }
  .chip {
    height: 34px;
    padding: 0 16px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text-2);
    font-weight: 600;
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .chip:hover {
    color: var(--text);
    background: var(--hover);
  }
  .chip.on {
    /* сама капсула — индикатор (lib/indicator), он переезжает между чипами */
    background: transparent;
    border-color: transparent;
    color: var(--accent-ink);
  }
  .chips :global(.tab-ind.pill) {
    background: var(--accent);
  }
  h2 {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    margin: 22px 0 10px;
    font-size: calc(20px * var(--fs, 1));
    font-weight: 800;
  }
  .degraded {
    margin: 10px 0 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
  }
  .more {
    font-family: var(--font);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 400;
    color: var(--text-2);
  }
  .more:hover {
    color: var(--text);
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 18px;
  }
  .grid :global(.tile) {
    width: auto;
  }
  .variants {
    width: min(100%, 24rem);
    align-self: flex-end;
  }
  .list {
    display: flex;
    flex-direction: column;

  }
  .skeleton {
    display: flex;
    flex-direction: column;
    gap: 8px;
    margin-top: 22px;
  }
  .sk {
    height: 54px;
    border-radius: var(--radius-m);
    background: linear-gradient(90deg, var(--plate), var(--hover), var(--plate));
    background-size: 200% 100%;
    animation: shimmer 1.2s linear infinite;
  }
  @keyframes shimmer {
    to {
      background-position: -200% 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .sk {
      animation: none;
    }
  }
</style>
