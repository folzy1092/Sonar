<script lang="ts" module>
  // последний открытый из поиска код ссылки на плейлист — живёт дольше страницы поиска
  let saved: { key: string; items: SearchItems; local: Track[]; jobs: SearchRequest[]; tab: string; top: number; left: number; resultKey: string | null; picks: string[] } | null = null
  let openedListCode: string | null = null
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
  import { defaults, hasFilters, invalidRange, matchesSearch, saveableQuery, savedSearches, searchOwner, usesAnalysis, type SavedSearch } from '../lib/search-filters'
  import { privateSession } from '../lib/private-session.svelte'
  import { toast } from '../lib/toast.svelte'
  import { IMPLEMENTED } from '../lib/services'
  import { blendAnalysis } from '../player/blend/analyze.svelte'
  import { camelotName } from '../player/blend/camelot'
  import { offline } from '../lib/offline.svelte'
  import { matcher, orderMatches, trackFields } from '../lib/search-match'
  import { searchOfflineAsync, uniqueByRef } from '../lib/offline-core'

  /** Сколько файлов с компьютера показать в поиске. */
  const LOCAL_LIMIT = 20
  /** Сколько треков показать в офлайн-поиске (docs/OFFLINE.md §8.3). */
  const OFFLINE_LIMIT = 100
  const tab = $derived(search.tab)
  const artistLookup = $derived(search.query === search.artistQuery)
  $effect(() => {
    if (!artistLookup && search.artistQuery !== null) search.artistQuery = null
  })
  /** Какая вкладка на деле: в офлайне вкладок нет — только треки целиком. */
  const localOnly = $derived(search.localOnly)
  const view = $derived(localOnly ? 'Треки' : tab)
  const sourceName = $derived(search.source === 'all' ? t('подключённых сервисах') : t(byId(search.source)?.nameIn ?? 'Яндекс Музыке'))

  const categories = { Треки: 'tracks', Артисты: 'artists', Альбомы: 'albums', Плейлисты: 'playlists' } as const
  const kind = $derived(view === 'Все' ? null : categories[view])
  let more = $state.raw<SearchItems>(emptyItems())
  let picks = $state.raw<string[]>([])
  const priority = $derived(searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')))
  let filtersOpen = $state(false)
  let version = $state(0)
  const storageKey = $derived(privateSession.active ? null : account.signedIn
    ? searchOwner(account.server, account.user?.id ?? null) : account.checked ? 'sonar:search:v1:guest' : null)
  const bookmarks = $derived.by(() => {
    void version
    try { return savedSearches(storageKey ? localStorage.getItem(storageKey) : null) } catch { return [] }
  })
  function persist(items: SavedSearch[]) {
    if (!storageKey) return false
    try {
      localStorage.setItem(storageKey, JSON.stringify(items))
      version++
      return true
    } catch { toast.show(t('Не удалось сохранить')); return false }
  }
  const currentSearch = $derived.by(() => savedSearches(JSON.stringify([{
    query:search.query, source:search.source, filters:search.filters, localOnly,
  }]))[0])
  const alreadySaved = $derived(bookmarks.some(item => JSON.stringify(item) === JSON.stringify(currentSearch)))
  function openSaved(item: SavedSearch) {
    search.artistQuery = null
    search.source = item.source
    search.restoreText(item.query, !!item.localOnly)
    search.tab = 'Треки'
    search.filters = { ...item.filters }
    filtersOpen = false
  }
  function summary(item: SavedSearch) {
    const f = item.filters
    const range = (a?: number, b?: number) => a == null && b == null ? '' : [a ?? '…',b ?? '…'].join('–')
    const bpm = range(f.fromBpm,f.toBpm)
    const duration = range(f.fromSec,f.toSec)
    return [item.query, byId(f.service === 'all' ? item.source : f.service)?.name,
      (item.localOnly || f.offline) && t('Доступно офлайн'), f.year,
      duration && [t('Длительность, с'),duration].join(' '), bpm && bpm + ' BPM',
      f.key === 'missing' ? t('Без анализа') : f.key !== 'any' && camelotName(f.key),
    ].filter(Boolean).join(' · ')
  }
  function removeSaved(index: number) {
    const previous = bookmarks, owner = storageKey
    if (persist(previous.filter((_,i) => i !== index))) toast.show(t('Сохранённый поиск удалён'), 5000, {
      label:t('Отменить'), run:() => {
        if (owner === storageKey && !bookmarks.some(item => JSON.stringify(item) === JSON.stringify(previous[index])))
          persist([...bookmarks.slice(0,index), previous[index], ...bookmarks.slice(index)])
      },
    })
  }
  const filtered = $derived(hasFilters(search.filters))
  const withFacts = $derived(usesAnalysis(search.filters))
  const albums = $derived(new Map(more.albums.map(album => [album.ref, album])))
  const services = $derived([{id:'all',label:t('Любой сервис')}, ...IMPLEMENTED.map(item => ({id:item.id,label:t(item.name)}))])
  const keys = $derived([{id:'any',label:t('Любая тональность')},{id:'missing',label:t('Без анализа')},
    ...Array.from({length:24}, (_,i) => ({id:String(i),label:camelotName(i)}))])
  let localRows = $state.raw<Track[]>([])
  let reading = $state(false)
  let readFailed = $state(false)
  $effect(() => {
    readFailed = reading = false
    if (!withFacts) return
    const rows = [...new Set([...localRows,...more.tracks].map(track => track.ref))]
    if (!rows.length) return
    const request = new AbortController()
    reading = true
    untrack(() => void blendAnalysis.cachedOnly(rows, request.signal)
      .catch(() => { if (!request.signal.aborted) readFailed = true })
      .finally(() => { if (!request.signal.aborted) reading = false }))
    return () => request.abort()
  })
  function passes(track: Track) {
    if (!filtered) return true
    if (search.filters.key === 'missing' && (reading || readFailed)) return false
    return matchesSearch(track, search.filters, offline.refs, albums, withFacts ? blendAnalysis.peek(track.ref) : undefined)
  }
  const tracks = $derived(filtered ? more.tracks.filter(passes) : more.tracks)
  const groups = $derived(search.source === 'all' && !localOnly
    ? recordingGroups(tracks, priority) : tracks.map(track => [track]))
  const results = $derived(groups.map(group => group.find(track => picks.includes(track.ref)) ?? group[0]))

  function choose(group: Track[], ref: string) {
    picks = [...picks.filter(pick => !group.some(track => track.ref === pick)), ref]
  }
  const localHits = $derived(filtered ? localRows.filter(passes) : localRows)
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
    openedListCode = null
    saved = null
    departure = null
    more = emptyItems()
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
  const listCode = $derived(artistLookup || localOnly ? null : listShareCode(search.query))
  $effect(() => {
    if (!listCode) {
      openedListCode = null
      return
    }
    if (listCode === openedListCode) return
    openedListCode = listCode
    router.go('shared', listCode)
  })
  const link = $derived(!artistLookup && !localOnly && !listCode && looksLikeLink(search.query) ? search.query.trim() : null)

  const identity = $derived(JSON.stringify([search.query.trim(), search.source, account.sessionGeneration, importScopeEpoch(), localOnly, artistLookup]))
  $effect(() => {
    const key = identity
    const q = search.query.trim()
    const src = search.source
    const off = localOnly
    const scope = settings.verifiedProfileStamp()
    error = null
    departure = null
    const my = ++seq
    const cached = saved?.key === key ? saved : null
    saved = null
    picks = cached?.picks ?? []
    jobs = []
    localRows = []
    more = emptyItems()
    loading = false
    if (!q || link || listCode) return
    const current = () => my === seq && identity === key
    const scroller = chips?.closest('.scroll')
    if (cached) {
      more = cached.items
      jobs = cached.jobs
      localRows = cached.local
      search.tab = cached.tab as typeof SEARCH_TABS[number]
      void tick().then(() => {
        if (!current() || !scroller) return
        scroller.scrollTop = cached.top
        if (cached.resultKey) {
          const tile = scroller.querySelector<HTMLElement>(`[data-search-key="${CSS.escape(cached.resultKey)}"]`)
          // Фокус возвращает обработчик кэша. Сохранённый сдвиг нужен до focusin,
          // иначе навигация запомнит только что созданную полку в начале списка.
          if (tile?.parentElement) tile.parentElement.scrollLeft = cached.left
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
      void searchFiles(q, my)
      const order = src === 'all' ? searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order')) : [src]
      jobs = requests(order)
      await Promise.all(jobs.map(job => fetchPage(job)))
      if (!current()) return
      loading = false
      const preferred = byId(settings.get('search.preferred'))?.id
      if (src !== 'all' || !preferred || !jobs.some(job => job.src === preferred && job.kind === 'tracks' && !job.error)) return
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
        saved = { key, picks, items: more, local: localRows, jobs: $state.snapshot(jobs), tab, resultKey: departure?.resultKey ?? null, left: departure?.left ?? 0, top: departure?.top ?? scroller?.scrollTop ?? 0 }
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
    <h2>{t('На этом компьютере')} {#if short && localHits.length > 3}<button class="more" onclick={() => (search.tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list">
      {#each short ? localHits.slice(0, 3) : localHits as lt, i (lt.ref)}
        <TrackRow searchKey={'track:' + lt.ref} track={lt} onplay={() => playLocal(i)} />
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
    {#each SEARCH_TABS as tb (tb)}
      <button class="chip" class:on={tab === tb} onclick={() => (search.tab = tb)}>{t(tb)}</button>
    {/each}
  </div>
{/if}

{#if !link && !listCode && (view === 'Все' || view === 'Треки')}
  <div class="search-tools">
    <button type="button" class="chip" aria-expanded={filtersOpen} onclick={() => filtersOpen = !filtersOpen}>
      <Icon name="adjustments" size={16} />{t('Фильтры поиска')}
    </button>
    {#if filtered}
      <button type="button" class="chip" onclick={() => search.filters = defaults()}>{t('Сбросить фильтры')}</button>
    {/if}
    {#if !filtersOpen && bookmarks.length}
      <button type="button" class="chip" onclick={() => filtersOpen = true}>{t('Сохранённые поиски')} · {bookmarks.length}</button>
    {/if}
  </div>
  {#if filtersOpen}
    <form class="filters" aria-label={t('Фильтры поиска')} onsubmit={event => {
      event.preventDefault()
      if (currentSearch && !alreadySaved && persist([currentSearch, ...bookmarks])) toast.show(t('Сохранено'))
    }}>
      <div class="field-grid">
        <SonarSelect label={t('Источник')} value={search.filters.service} options={services}
          onchange={id => search.filters.service = id === 'all' ? 'all' : byId(id)?.id ?? 'all'} />
        <SonarSelect label={t('Тональность')} value={String(search.filters.key)} options={keys}
          onchange={id => search.filters.key = id === 'any' || id === 'missing' ? id : Number(id)} />
        <label>{t('Год выпуска')}<input type="number" min="1000" max="9999" bind:value={search.filters.year} /></label>
        <fieldset>
          <legend>{t('Длительность, с')}</legend>
          <input aria-label={t('От')} placeholder={t('От')} type="number" min="0" step="any" bind:value={search.filters.fromSec} />
          <input aria-label={t('До')} placeholder={t('До')} type="number" min="0" step="any" bind:value={search.filters.toSec} />
        </fieldset>
        <fieldset>
          <legend>BPM</legend>
          <input aria-label={t('От')} placeholder={t('От')} type="number" min="0" step="any" bind:value={search.filters.fromBpm} />
          <input aria-label={t('До')} placeholder={t('До')} type="number" min="0" step="any" bind:value={search.filters.toBpm} />
        </fieldset>
        <button class="chip" type="button" aria-pressed={search.filters.offline} onclick={() => search.filters.offline = !search.filters.offline}>
          <Icon name={search.filters.offline ? 'check' : 'cloudDown'} size={16} />{t('Доступно офлайн')}
        </button>
      </div>
      <div class="search-tools">
        <span role="status">{invalidRange(search.filters) ? t('Начало диапазона больше конца') : t('Фильтры применяются к найденным трекам.')}</span>
        {#if storageKey && saveableQuery(search.query)}
          <button class="chip" type="submit" disabled={!currentSearch || alreadySaved}>{alreadySaved ? t('Сохранено') : t('Сохранить поиск')}</button>
        {/if}
      </div>
      {#if bookmarks.length}
        <h3>{t('Сохранённые поиски')}</h3>
        <div class="search-tools">
          {#each bookmarks as item,i}
            <div class="bookmark">
              <button type="button" class="chip" onclick={() => openSaved(item)}>{summary(item)}</button>
              <button type="button" class="chip" aria-label={t('Удалить сохранённый поиск') + ' · ' + item.query} onclick={() => removeSaved(i)}><Icon name="x" size={15} /></button>
            </div>
          {/each}
        </div>
      {/if}
    </form>
  {/if}
  {#if withFacts && (reading || readFailed)}
    <p role="status">{reading ? t('Ищу…') : t('Не получилось')}</p>
  {:else if filtered && !loading && !results.length && !localHits.length && (localRows.length || more.tracks.length)}
    <p role="status">{t('Нет совпадений с фильтрами')}</p>
  {/if}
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
        <TrackRow searchKey={'track:' + track.ref} {track} index={i} onplay={() => playTrack(i)} />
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
  {#if !localOnly && next.length && (!all || empty || next.some(job => job.kind !== 'more' && !more[job.kind].length))}
    <div class="degraded" use:nearEnd>
      {#each next as job (job.src + job.kind)}
        {#if job.kind !== 'more' && (!all || !more[job.kind].length) && (job.cursor !== 0 || !loading)}
          <button class="chip" disabled={job.busy} onclick={() => fetchPage(job)}>
            {[job.busy ? t('Ищу…') : t('Показать ещё'), search.source === 'all' && byId(job.src)?.name, all && t(labels[job.kind])].filter(Boolean).join(' · ')}
          </button>
        {/if}
      {/each}
    </div>
  {:else if !all && !localOnly && !loading && !failed.length && kind && more[kind].length}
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
  .search-tools, .bookmark, .filters fieldset { display:flex; align-items:center; gap:var(--sp-2); flex-wrap:wrap }
  .search-tools { margin-block:var(--sp-2); color:var(--text-2) }
  .search-tools .chip, .filters .chip { display:inline-flex; gap:var(--sp-2); align-items:center; min-height:36px; height:auto; padding-block:6px; overflow-wrap:anywhere }
  .filters { padding:var(--sp-3); background:var(--plate); border-radius:16px }
  .field-grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,max(30%,255px)),1fr)); gap:var(--sp-3); align-items:start }
  .bookmark { flex-wrap:nowrap; max-width:100% }
  .bookmark .chip:first-child { min-width:0; text-align:left }
  .bookmark .chip:last-child { flex-shrink:0 }
  .filters label { display:grid; gap:var(--sp-1) }
  .filters fieldset { min-width:0; padding:0; margin:0; border:0 }
  .filters legend { margin-bottom:var(--sp-1) }
  .filters input { flex:1; min-width:0; width:100%; height:34px; padding:0 10px; border-radius:999px; background:var(--surface-2); border:1px solid var(--card-line); user-select:text; font-variant-numeric:tabular-nums }
  .filters input:focus { border-color:var(--border-strong) }
  .filters .chip[aria-pressed=true] { background:var(--accent); color:var(--accent-ink) }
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
