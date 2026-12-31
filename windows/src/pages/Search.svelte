<script lang="ts" module>
  // последний открытый из поиска код ссылки на плейлист — живёт дольше страницы поиска
  let saved: { key: string; items: SearchItems; local: Track[]; jobs: SearchRequest[]; top: number; left: number; resultKey: string | null; picks: string[] } | null = null
</script>

<script lang="ts">
  import { tick, untrack, type Snippet } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import Shelf from '../components/Shelf.svelte'
  import { cascade } from '../lib/cascade'
  import { indicator } from '../lib/indicator'
  import EmptyState from '../components/EmptyState.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import Tile from '../components/Tile.svelte'
  import { compact, tracksText } from '../lib/format'
  import { openRef } from '../app/router.svelte'
  import { search, SEARCH_TABS } from '../app/search.svelte'
  import { searchResults } from '../lib/search-navigation'
  import { onImportScopeChange, importScopeEpoch } from '../lib/import-scope'
  import { router } from '../app/router.svelte'
  import { settingsPanel } from './settings-section.svelte'
  import { api, errorText, onLocalFilesChanged, looksLikeLink, rawError, type SearchItems, type Track } from '../lib/api'
  import SearchLink from './SearchLink.svelte'
  import AppleCatalogSearch from '../components/AppleCatalogSearch.svelte'
  import { listShareCode } from '../lib/list-share'
  import { player } from '../player/player.svelte'
  import { playStation } from '../player/autoplay.svelte'
  import { settings } from '../lib/settings.svelte'
  import { searchHistory } from '../lib/search-history.svelte'
  import { t, tn } from '../lib/i18n.svelte'
  import { byId, serviceOf } from '../lib/services'
  import SonarSelect from '../components/SonarSelect.svelte'
  import { orderMore, recordingGroups, searchOrder, upgradeCandidates } from '../lib/unified-search'
  import { account } from '../lib/account.svelte'
  import { paged, requests, appendUnique, readPage, emptyItems, withTimeout, type SearchRequest } from '../lib/search-pages'
  import { offline } from '../lib/offline.svelte'
  import { toast } from '../lib/toast.svelte'
  import { removedTracks } from '../lib/removed-tracks.svelte'
  import { validVersionSearchText } from '../lib/local'
  import { isCatalogInput } from '../lib/catalog-external'
  import { matcher, orderMatches, trackFields } from '../lib/search-match'
  import { searchOfflineAsync, uniqueByRef } from '../lib/offline-core'

  /** Сколько файлов с компьютера показать в поиске. */
  const LOCAL_LIMIT = 20
  /** Сколько треков показать в офлайн-поиске (docs/OFFLINE.md §8.3). */
  const OFFLINE_LIMIT = 100
  const tab = $derived(search.tab)
  const versions = $derived(search.versions)
  const invalidVersionQuery = $derived(versions && !validVersionSearchText(search.query.trim()))
  const artistLookup = $derived(!versions && search.query === search.artistQuery)
  $effect(() => {
    if (!artistLookup && search.artistQuery !== null) search.artistQuery = null
  })
  /** Какая вкладка на деле: в офлайне вкладок нет — только треки целиком. */
  const localOnly = $derived(search.localOnly)
  const view = $derived(localOnly || versions ? 'Треки' : tab)
  const catalog = $derived(!localOnly && !versions && account.user ? search.catalog : null)
  const catalogTabs = $derived(SEARCH_TABS.filter(tb => tb !== 'Все' && (catalog !== 'apple' || tb !== 'Плейлисты')))
  const catalogKind = $derived(view === 'Артисты' ? 'artist' : view === 'Альбомы' ? 'album' : view === 'Плейлисты' && catalog === 'deezer' ? 'playlist' : 'track')
  const sourceName = $derived(search.source === 'all' ? t('подключённых сервисах') : t(byId(search.source)?.nameIn ?? 'Яндекс Музыке'))

  const categories = { Треки: 'tracks', Артисты: 'artists', Альбомы: 'albums', Плейлисты: 'playlists' } as const
  const kind = $derived(view === 'Все' ? null : categories[view])
  let more = $state.raw<SearchItems>(emptyItems())
  let resultsIdentity = $state('')
  let picks = $state.raw<string[]>([])
  const priority = $derived(searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')))
  let localRows = $state.raw<Track[]>([])
  const tracks = $derived(more.tracks)
  const groups = $derived(search.source === 'all' && !localOnly && !versions
    ? recordingGroups(tracks, priority) : tracks.map(track => [track]))
  const results = $derived(groups.map(group => group.find(track => picks.includes(track.ref)) ?? group[0]))

  function choose(group: Track[], ref: string) {
    picks = [...picks.filter(pick => !group.some(track => track.ref === pick)), ref]
  }
  const localHits = $derived(localRows)
  let jobs = $state<SearchRequest[]>([])
  const visible = $derived(jobs.filter(job => !kind || job.kind === kind || (kind !== 'tracks' && job.kind === 'more')))
  const failed = $derived(visible.filter(job => job.error && (!job.disconnected || search.source !== 'all' || visible.every(j => j.disconnected))))
  const next = $derived(visible.filter(job => paged(job.src) && job.cursor !== null && !job.error))
  const labels = { tracks: 'Треки', artists: 'Артисты', albums: 'Альбомы', playlists: 'Плейлисты' }
  const empty = $derived(!results.length && !localHits.length && !more.artists.length && !more.albums.length && !more.playlists.length)
  let loading = $state(false)
  const score = $derived(matcher(search.query))
  const exactArtist = $derived(!!more.artists[0] && score([more.artists[0].name]) === 0)
  const tracksFirst = $derived(!!results[0] && !!localHits[0] &&
    score(trackFields(results[0])) < score(trackFields(localHits[0])))
  // Локальная команда отдаёт первые совпадения по исполнителю. Остальные
  // могут оказаться точнее, в том числе для одной буквы и длинных названий.
  // Один снимок на экран. При пересканировании или смене сессии старые файлы не используем.
  let files: Promise<Track[]> | null = null
  const position = $derived(search.position(localOnly))
  // После очистки поля даже тот же текст задаёт новый поиск, без старой прокрутки.
  $effect(() => { void position })
  const navigation = $derived({ place: position, tracks: [...localHits, ...results], extra: more })
  let seq = 0
  $effect(() => onLocalFilesChanged(() => { files = null }))
  $effect(() => onImportScopeChange(() => {
    ++seq
    files = null
    search.openedListCode = null
    saved = null
    departure = null
    more = emptyItems()
    resultsIdentity = ''
    localRows = []
    jobs = []
    picks = []
    loading = false
    error = null
  }))

  let error = $state<string | null>(null)
  let departure: { resultKey: string; top: number; left: number } | null = null

  function rememberResult(event: MouseEvent) {
    const tile = event.target instanceof Element ? event.target.closest<HTMLElement>('[data-search-key]') : null
    if (!tile?.dataset.searchKey) return
    departure = { resultKey: tile.dataset.searchKey, top: tile.closest('.scroll')?.scrollTop ?? 0,
      left: tile.parentElement?.scrollLeft ?? 0 }
  }

  function openArtist(artist: SearchItems['artists'][number]) {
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
  const listCode = $derived(versions || artistLookup || localOnly ? null : listShareCode(search.query))
  $effect(() => {
    if (!listCode) {
      search.openedListCode = null
      return
    }
    if (listCode === search.openedListCode) return
    search.openedListCode = listCode
    router.go('shared', listCode)
  })
  const link = $derived(!versions && !artistLookup && !localOnly && !listCode && (looksLikeLink(search.query) || isCatalogInput(search.query)) ? search.query.trim() : null)

  const identity = $derived(JSON.stringify([search.query.trim(), search.source, account.sessionGeneration, importScopeEpoch(), localOnly, artistLookup, versions, search.serviceGeneration, catalog]))
  $effect(() => {
    const key = identity
    const q = search.query.trim()
    const src = search.source
    const off = localOnly
    const compareVersions = versions
    const scope = settings.verifiedProfileStamp()
    error = null
    departure = null
    const my = ++seq
    const cached = saved?.key === key ? saved : null
    resultsIdentity = key
    saved = null
    picks = cached?.picks ?? []
    jobs = []
    localRows = []
    more = emptyItems()
    loading = false
    if (!q || link || listCode || invalidVersionQuery || catalog) return
    const current = () => my === seq && identity === key
    const scroller = chips?.closest('.scroll')
    if (cached) {
      more = cached.items
      jobs = cached.jobs
      localRows = cached.local
      void tick().then(() => {
        if (!current() || !scroller) return
        scroller.scrollTop = cached.top
        if (cached.resultKey) {
          const tile = scroller.querySelector<HTMLElement>(`[data-search-key="${CSS.escape(cached.resultKey)}"]`)
          // Фокус возвращает обработчик кэша. Сохранённый сдвиг нужен до focusin,
          // иначе навигация запомнит только что созданную полку в начале списка.
          if (tile?.parentElement) tile.parentElement.scrollLeft = cached.left
          if (document.activeElement === document.body || document.activeElement?.closest('[data-route-history]'))
            tile?.focus({ preventScroll: true })
        }
      })
    }
    loading = !cached
    const timer = setTimeout(async () => {
      if (!current() || cached) return
      if (off) {
        try {
          const hits = await searchOfflineAsync(await offline.pool({ variants: true }), q, OFFLINE_LIMIT, current)
          if (hits && current()) more = { ...emptyItems(), tracks: hits }
        } catch (e) {
          if (current()) error = errorText(e)
        } finally {
          if (current()) loading = false
        }
        return
      }
      // A selected provider in comparison mode means that provider only. Local
      // alternatives remain available by explicitly choosing All or offline search.
      if (!compareVersions || src === 'all') void searchFiles(q, my)
      const order = src === 'all' ? searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')) : [src]
      // For versions, don't ask for artist/album/playlist suggestions or resolve preferred twins.
      jobs = compareVersions ? requests(order).filter(job => job.kind === 'tracks') : requests(order)
      await Promise.all(jobs.map(job => fetchPage(job)))
      if (!current()) return
      loading = false
      const preferred = byId(settings.get('search.preferred'))?.id
      if (compareVersions || src !== 'all' || !preferred || !jobs.some(job => job.src === preferred && job.kind === 'tracks' && !job.error)) return
      const candidates = upgradeCandidates(more.tracks, preferred)
      if (!candidates.length) return
      const twins = await api.preferredTwins(candidates, preferred, scope).catch(() => null)
      if (!current() || !twins) return
      const exact = candidates.flatMap(row => {
        const twin = twins[row.ref]
        return twin && recordingGroups([row, twin], order).length === 1 ? [twin] : []
      })
      if (exact.length) more = { ...more, tracks: appendUnique(more.tracks, exact) }
    }, off ? 160 : 350)
    return () => {
      ++seq
      clearTimeout(timer)
      clearTimeout(historyTimer)
      historyTimer = undefined
      if (!off && !loading && jobs.length && !jobs.some(job => job.busy) && identity === key)
        saved = { key, picks, items: more, local: localRows, jobs: $state.snapshot(jobs), resultKey: departure?.resultKey ?? null, left: departure?.left ?? 0, top: departure?.top ?? scroller?.scrollTop ?? 0 }
    }
  })

  async function searchFiles(q: string, my: number) {
    const direct = await api.localSearch(q, LOCAL_LIMIT).catch(() => [])
    if (my !== seq) return
    localRows = uniqueByRef(orderMatches(direct, q, trackFields))
    const rank = matcher(q)
    if (localRows.length >= LOCAL_LIMIT && localRows.every(t => rank(trackFields(t)) === 0)) return
    const current = files ??= api.localTracks()
    try {
      const pool = await current
      const active = () => my === seq && files === current
      if (!active()) return
      const hits = await searchOfflineAsync([...direct, ...pool], q, LOCAL_LIMIT, active)
      if (hits && active()) localRows = hits
    } catch {
      if (files === current) files = null
    }
  }

  async function fetchPage(job: SearchRequest) {
    if (job.busy || job.cursor === null || localOnly || !jobs.includes(job)) return
    const key = identity, my = seq, q = search.query.trim()
    const current = () => key === identity && my === seq && !localOnly
    const { kind, src, cursor } = job
    job.busy = true
    job.error = ''
    job.disconnected = false
    job.reconnect = false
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
        incoming = { ...emptyItems(), tracks: await withTimeout(api.search(q, src, 30, settings.verifiedProfileStamp())) }
      } else {
        incoming = { ...emptyItems(), ...await withTimeout(api.searchMore(q, src)) }
      }
      if (!current()) return
      job.cursor = cursorAfter
      // Первые ответы разных сервисов ранжируем вместе. Следующие страницы
      // сортируем отдельно, чтобы уже показанные строки не меняли место.
      const tracks = !incoming.tracks.length ? more.tracks : cursor === 0
        ? uniqueByRef(orderMatches([...more.tracks, ...incoming.tracks], q, trackFields))
        : appendUnique(more.tracks, orderMatches(incoming.tracks, q, trackFields))
      const page = cursor === 0 ? incoming : orderMore(incoming, q)
      const combined = {
        artists: appendUnique(more.artists, page.artists),
        albums: appendUnique(more.albums, page.albums),
        playlists: appendUnique(more.playlists, page.playlists),
      }
      const extra = cursor === 0 ? orderMore(combined, q) : combined
      more = { tracks, ...extra }
      if (!historyTimer && cursor === 0 && !empty)
        historyTimer = setTimeout(() => { if (current()) searchHistory.add({ kind: 'query', query: q }) }, 1200)
    } catch (e) {
      if (current()) {
        job.error = errorText(e)
        const raw = rawError(e)
        job.disconnected = raw.includes('не подключ')
        job.reconnect = /\bHTTP 401\b/i.test(raw)
      }
    } finally {
      if (current()) job.busy = false
    }
  }

  function hasVisiblePage(kind: 'tracks' | 'artists' | 'albums' | 'playlists') {
    return kind === 'tracks' ? results.length > 0 : more[kind].length > 0
  }

  function nearEnd(node: HTMLElement) {
    const observer = new IntersectionObserver(([entry]) => {
      if (!entry.isIntersecting || !kind || !hasVisiblePage(kind)) return
      for (const job of next) if (job.cursor !== 0) void fetchPage(job)
    })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }

  function playLocal(i: number) {
    void player.playList(localHits, i, 'search')
  }

  /** Deliberately play one catalog selection, never an adjacent version or a row from an old query. */
  function playVersion(ref: string, key: string, local = false) {
    if (!versions || identity !== key || resultsIdentity !== key || invalidVersionQuery || router.page !== 'search') return
    const row = (local ? localHits : results).find(track => track.ref === ref)
    if (!row || !row.available || removedTracks.refs.has(row.ref) || !offline.allows(row)) return toast.show(t('Этот трек недоступен'))
    searchHistory.add({kind: 'track', query: search.query, ref: row.ref, title: row.title, subtitle: row.artist, cover_url: row.cover_url})
    void player.playList([row], 0, 'search')
  }

  function openServices() {
    settingsPanel.show('services')
  }
</script>

{#snippet localBlock(short: boolean)}
  {#if localHits.length}
    <h2>{t('На этом компьютере')} {#if short && localHits.length > 3}<button class="more" onclick={() => (search.tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list">
      {#each short ? localHits.slice(0, 3) : localHits as lt, i (lt.ref)}
        {#if versions}
          {@const key = identity}
          <TrackRow searchKey={'track:' + lt.ref} track={lt} preview stat={t('Локальные файлы')} onplay={() => playVersion(lt.ref, key, true)} />
        {:else}
          <TrackRow searchKey={'track:' + lt.ref} track={lt} onplay={() => playLocal(i)} />
        {/if}
      {/each}
    </div>
  {/if}
{/snippet}

{#if localOnly && !offline.on}
  <div class="chips reconnect">
    <span>{t('Доступно офлайн')}</span>
    <button class="chip" onclick={() => search.submit()}>{t('Найти в сервисах')}</button>
  </div>
{:else if !link && !localOnly}
  <div class="chips" bind:this={chips} use:indicator={{ key: tab, kind: 'pill' }}>
    {#each catalog ? catalogTabs : SEARCH_TABS as tb (tb)}
      <button class="chip" class:on={tab === tb} onclick={() => { if (tb !== 'Треки') search.versions = false; search.tab = tb }}>{t(tb)}</button>
    {/each}
  </div>
{/if}

{#if versions}
  <p class="degraded" role="note">{t('E — метка сервиса о нецензурной лексике. Без неё версия может быть как оригинальной, так и отредактированной.')}<br>{t('При прослушивании действуют обычные настройки источника и резерва.')}</p>
{/if}

{#each failed as job}
  <p class="degraded" role="status">
    {byId(job.src)?.name} · {job.kind === 'more' ? t('Артисты') + ', ' + t('Альбомы') + ', ' + t('Плейлисты') : t(labels[job.kind])}
    · {job.error}
    {#if job.disconnected || job.reconnect}<button class="chip" onclick={openServices}>{t('Открыть «Сервисы»')}</button>{/if}
    {#if !job.disconnected}<button class="chip" onclick={() => fetchPage(job)}>{t('Повторить')}</button>{/if}
  </p>
{/each}

{#if invalidVersionQuery}
  <EmptyState icon="search" title={t('Не получилось')} text={t('Укажи название и исполнителя без ссылок (до 512 символов).')} />
{:else if link}
  {#key search.serviceGeneration}<SearchLink url={link} />{/key}
{:else if catalog && search.query.trim()}
  {#key identity}
    <AppleCatalogSearch provider={catalog} query={search.query.trim()} autoKind={catalogKind} />
  {/key}
{:else if localOnly && !error && (!search.query.trim() || (!loading && !results.length))}
  <EmptyState
    icon="wifiOff"
    title={search.query.trim() ? t('Ничего не нашлось') : t('Офлайн-режим')}
    text={offline.on ? t('В офлайне ищем только среди скачанного и локального.') : t('Доступно офлайн')}
  />
{:else if !search.query.trim()}
  <EmptyState icon="search" title={t('Что включить?')} text={t('Ищи треки в SoundCloud и Яндекс Музыке — или вставь ссылку на трек, альбом или плейлист.')} />
{:else if error}
  <EmptyState icon="wifiOff" title={t('Не получилось')} text={error} />
{:else if loading && empty}
  <div class="skeleton" aria-label={t('Ищу…')}>
    {#each { length: 6 } as _, i (i)}<div class="sk"></div>{/each}
  </div>
{:else if empty && !failed.length && !next.length}
  <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('По запросу «{query}» в {source} пусто.', { query: search.query.trim(), source: sourceName })} />
{:else}
  {@const all = view === 'Все'}
  {#key view}<div class="tab-in" use:searchResults={navigation} onclickcapture={rememberResult}>
  {#if all && exactArtist}
    <h2>{t('Артисты')}</h2>
    {@render rowOrGrid(all, artistsTiles)}
  {/if}
  {#if (all || view === 'Треки') && !tracksFirst}{@render localBlock(all)}{/if}
  {#if (all || view === 'Треки') && results.length}
    <h2>{t('Треки')} {#if all && (results.length > 5 || next.some(job => job.kind === 'tracks' && job.cursor !== 0))}<button class="more" onclick={() => (search.tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list">
      {#each all ? results.slice(0, 5) : results as track, i (groups[i][0].ref)}
        {@const group = groups[i]}
        {#if versions}
          {@const key = identity}
          <TrackRow searchKey={'track:' + track.ref} {track} index={i} preview stat={t(byId(serviceOf(track.ref))?.name ?? '')} onplay={() => playVersion(track.ref, key)} />
        {:else}
          <TrackRow searchKey={'track:' + track.ref} {track} index={i} onplay={() => playTrack(i)} />
        {/if}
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
  {#if (all || view === 'Треки') && tracksFirst}{@render localBlock(all)}{/if}
  {#if ((all && !exactArtist) || view === 'Артисты') && more.artists.length}
    <h2>{t('Артисты')} {#if all}<button class="more" onclick={() => (search.tab = 'Артисты')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, artistsTiles)}
  {/if}
  {#if (all || view === 'Альбомы') && more.albums.length}
    <h2>{t('Альбомы')} {#if all}<button class="more" onclick={() => (search.tab = 'Альбомы')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, albumsTiles)}
  {/if}
  {#if (all || view === 'Плейлисты') && more.playlists.length}
    <h2>{t('Плейлисты')} {#if all}<button class="more" onclick={() => (search.tab = 'Плейлисты')}>{t('Показать все')}</button>{/if}</h2>
    {@render rowOrGrid(all, playlistsTiles)}
  {/if}
  {#if !all && !failed.length && !next.length && !loading && ((view === 'Треки' && !results.length && !localHits.length) || (view === 'Артисты' && !more.artists.length) || (view === 'Альбомы' && !more.albums.length) || (view === 'Плейлисты' && !more.playlists.length))}
    <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('{what} по запросу «{query}» не нашлись.', { what: t(view), query: search.query.trim() })} />
  {/if}
  {#if !localOnly && next.length && (!all || empty || next.some(job => job.kind !== 'more' && !hasVisiblePage(job.kind)))}
    <div class="degraded" use:nearEnd>
      {#each next as job (job.src + job.kind)}
        {#if job.kind !== 'more' && (!all || !hasVisiblePage(job.kind)) && (job.cursor !== 0 || !loading)}
          <button class="chip" disabled={job.busy} onclick={() => fetchPage(job)}>
            {[job.busy ? t('Ищу…') : t('Показать ещё'), search.source === 'all' && byId(job.src)?.name, all && t(labels[job.kind])].filter(Boolean).join(' · ')}
          </button>
        {/if}
      {/each}
    </div>
  {:else if !all && !localOnly && !loading && !failed.length && kind && hasVisiblePage(kind)}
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
  {#each more.artists as a (a.ref)}
    <Tile
      searchKey={'artist:' + a.ref}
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
    <Tile searchKey={'album:' + a.ref} title={a.title} subtitle={a.artist} meta={a.year ? String(a.year) : undefined} image={a.cover_url} icon="disc" onclick={() => (searchHistory.add({ kind: 'album', query: search.query, ref: a.ref, title: a.title, subtitle: a.artist, cover_url: a.cover_url }), openRef(a.ref))} />
  {/each}
{/snippet}

{#snippet playlistsTiles()}
  {#each (view === 'Все' ? more.playlists.slice(0, 6) : more.playlists) as p (p.ref)}
    <Tile searchKey={'playlist:' + p.ref} title={p.title} subtitle={p.owner} meta={p.track_count ? tracksText(p.track_count) : undefined} image={p.cover_url} onclick={() => (searchHistory.add({ kind: 'playlist', query: search.query, ref: p.ref, title: p.title, subtitle: p.owner, cover_url: p.cover_url }), openRef(p.ref))} />
  {/each}
{/snippet}

<style>
  .chips {
    display: flex;
    gap: 8px;
  }
  .reconnect {
    align-items: center;
    flex-wrap: wrap;
    color: var(--text-2);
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
