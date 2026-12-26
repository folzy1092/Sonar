<script lang="ts" module>
  // последний открытый из поиска код ссылки на плейлист — живёт дольше страницы поиска
  let openedListCode: string | null = null
</script>

<script lang="ts">
  import type { Snippet } from 'svelte'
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
  import { router } from '../app/router.svelte'
  import { settingsPanel } from './settings-section.svelte'
  import { api, errorText, onLocalFilesChanged, looksLikeLink, rawError, type SearchMore, type Track } from '../lib/api'
  import SearchLink from './SearchLink.svelte'
  import { listShareCode } from '../lib/list-share'
  import { player } from '../player/player.svelte'
  import { playStation } from '../player/autoplay.svelte'
  import { settings } from '../lib/settings.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { searchHistory } from '../lib/search-history.svelte'
  import { t } from '../lib/i18n.svelte'
  import { byId, type ServiceId } from '../lib/services'
  import { mergeMore, mergeTracks, orderMore, searchOrder, upgradeCandidates, upgradeToPreferred } from '../lib/unified-search'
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

  let results = $state<Track[]>([])
  /** Совпадения среди файлов «Папок с музыкой» — отдельным блоком над результатами сервиса. */
  let localHits = $state<Track[]>([])
  let more = $state<SearchMore>({ artists: [], albums: [], playlists: [] })
  let loading = $state(false)
  let error = $state<string | null>(null)
  /** Сервис не подключён (узнаём по исходному тексту ошибки, на любом языке) — кнопка «Сервисы». */
  let notConnected = $state(false)
  /** Сервисы единого поиска, что подключены, но не ответили (ошибка, а не «не подключён») — строка под вкладками. */
  let unresponsive = $state<ServiceId[]>([])
  const unresponsiveNote = $derived(
    unresponsive.length === 1
      ? t('{name}: нет ответа — треков оттуда в выдаче нет', { name: byId(unresponsive[0])?.name ?? unresponsive[0] })
      : unresponsive.length
        ? t('Не ответили: {names}', { names: unresponsive.map((id) => byId(id)?.name ?? id).join(', ') })
        : '',
  )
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
    results = []
    localHits = []
    more = { artists: [], albums: [], playlists: [] }
    loading = notConnected = false
    unresponsive = []
    error = null
  }))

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

  // Офлайн ждём 160 мс, перед обращением к провайдерам 350 мс; устаревшие ответы отбрасываются.
  $effect(() => {
    const q = search.query.trim()
    const src = search.source
    const off = localOnly
    // Ни одна строка прежнего запроса не должна оставаться доступной по новому тексту.
    results = []
    localHits = []
    more = { artists: [], albums: [], playlists: [] }
    error = null
    notConnected = false
    unresponsive = []
    if (!q || listCode || (!artistLookup && !off && looksLikeLink(q))) {
      loading = false
      return
    }
    const my = ++seq
    const scope = settings.verifiedProfileStamp()
    loading = true
    const timer = setTimeout(async () => {
      if (my !== seq) return
      if (off) {
        await searchLocalOnly(q, my)
        return
      }
      void searchFiles(q, my)
      if (src === 'all') {
        await searchAll(q, my, scope)
        return
      }
      api
        .searchMore(q, src)
        .then((m) => my === seq && (more = orderMore(m, q)))
        .catch(() => my === seq && (more = { artists: [], albums: [], playlists: [] }))
      try {
        const found = await api.search(q, src, 30, scope)
        if (my === seq) {
          results = uniqueByRef(orderMatches(found, q, trackFields))
          // запрос с результатами — в историю (только если 1.2 с его не меняли)
          if (found.length) setTimeout(() => my === seq && searchHistory.add({ kind: 'query', query: q }), 1200)
        }
      } catch (e) {
        if (my === seq) {
          results = []
          error = errorText(e)
          notConnected = rawError(e).includes('не подключ')
        }
      } finally {
        if (my === seq) loading = false
      }
    }, off ? 160 : 350)
    return () => { ++seq; clearTimeout(timer) }
  })

  async function searchFiles(q: string, my: number) {
    const direct = await api.localSearch(q, LOCAL_LIMIT).catch(() => [])
    if (my !== seq) return
    localHits = uniqueByRef(orderMatches(direct, q, trackFields))
    const rank = matcher(q)
    if (localHits.length >= LOCAL_LIMIT && localHits.every(t => rank(trackFields(t)) === 0)) return
    const current = files ??= api.localTracks()
    try {
      const pool = await current
      const active = () => my === seq && files === current
      if (!active()) return
      const hits = await searchOfflineAsync([...direct, ...pool], q, LOCAL_LIMIT, active)
      if (hits && active()) localHits = hits
    } catch {
      if (files === current) files = null
    }
  }

  /** Единый поиск: все сервисы параллельно, выдача пересобирается по мере ответов — предпочтительный
   *  сервис всегда сверху, повторы склеиваются (lib/unified-search.ts). Не подключён — молча пропуск. */
  async function searchAll(q: string, my: number, scope?: string) {
    const order = searchOrder(settings.get('search.preferred'), settings.get('audio.fallback_order'))
    const tracks: Partial<Record<ServiceId, Track[]>> = {}
    const extra: Partial<Record<ServiceId, SearchMore>> = {}
    let failed = 0
    let lastError: unknown = null
    const broken: ServiceId[] = []
    const one = async (id: ServiceId) => {
      api
        .searchMore(q, id)
        .then((m) => {
          extra[id] = m
          if (my === seq) more = orderMore(mergeMore(extra, order), q)
        })
        .catch(() => {})
      try {
        tracks[id] = await api.search(q, id, 30, scope)
        if (my === seq) results = mergeTracks(tracks, order, q)
      } catch (e) {
        failed++
        lastError = e
        if (!rawError(e).includes('не подключ')) broken.push(id)
      }
    }
    await Promise.all(order.map(one))
    if (my !== seq) return
    results = mergeTracks(tracks, order, q)
    if (failed < order.length) unresponsive = order.filter((id) => broken.includes(id))
    if (failed === order.length && lastError) {
      error = errorText(lastError)
      notConnected = true
    } else if (results.length) setTimeout(() => my === seq && searchHistory.add({ kind: 'query', query: q }), 1200)
    loading = false
    // точные версии приоритетного сервиса — уже поверх показанной выдачи, она не ждёт Rust
    upgradeResults(q, order, tracks, my, scope).catch(() => {})
  }

  /** Приоритетный сервис не всегда поднимает трек в своём сыром поиске — просим точные версии первых строк
   *  у Rust (`preferred_twins`) и подменяем ими чужие. Ошибка команды — выдача остаётся как была. */
  async function upgradeResults(q: string, order: ServiceId[], tracks: Partial<Record<ServiceId, Track[]>>, my: number, scope?: string) {
    const raw = settings.get('search.preferred')
    const preferred = typeof raw === 'string' ? byId(raw)?.id : undefined
    if (!preferred || !order.includes(preferred) || !tracks[preferred]) return
    const candidates = upgradeCandidates(results, preferred)
    if (!candidates.length) return
    try {
      const twins = await api.preferredTwins(candidates, preferred, scope)
      if (my === seq) results = upgradeToPreferred(results, twins, q)
    } catch {
      /* выдача остаётся как была */
    }
  }

  /** Офлайн: только скачанное и локальное, без сети и без вкладок сервисов. */
  async function searchLocalOnly(q: string, my: number) {
    localHits = []
    more = { artists: [], albums: [], playlists: [] }
    try {
      const active = () => my === seq && localOnly
      const found = await searchOfflineAsync(await offline.pool({ variants: true }), q, OFFLINE_LIMIT, active)
      if (found && active()) results = found
    } catch (e) {
      if (my === seq) {
        results = []
        error = errorText(e)
      }
    } finally {
      if (my === seq) loading = false
    }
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
  <div class="chips" use:indicator={{ key: tab, kind: 'pill' }}>
    {#each SEARCH_TABS as tb (tb)}
      <button class="chip" class:on={tab === tb} onclick={() => (search.tab = tb)}>{t(tb)}</button>
    {/each}
  </div>
{/if}

{#if unresponsiveNote && !link && !localOnly && !error && search.query.trim()}
  <p class="degraded">{unresponsiveNote}</p>
{/if}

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
  {#if localHits.length}
    <div use:searchResults={navigation}>{@render localBlock(false)}</div>
  {/if}
  <div class="err">
    <EmptyState icon="key" title={t('Не получилось')} text={error} />
    {#if notConnected}
      <button class="cta" onclick={openServices}>{t('Открыть «Сервисы»')}</button>
    {/if}
  </div>
{:else if loading && !results.length && !localHits.length && !more.artists.length && !more.albums.length && !more.playlists.length}
  <div class="skeleton" aria-label={t('Ищу…')}>
    {#each { length: 6 } as _, i (i)}<div class="sk"></div>{/each}
  </div>
{:else if !results.length && !localHits.length && !more.artists.length && !more.albums.length && !more.playlists.length}
  <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('По запросу «{query}» в {source} пусто.', { query: search.query.trim(), source: sourceName })} />
{:else}
  {@const all = view === 'Все'}
  {#key view}<div class="tab-in" use:searchResults={navigation}>
  {#if all && exactArtist}
    <h2>{t('Артисты')}</h2>
    {@render rowOrGrid(all, artistsTiles)}
  {/if}
  {#if (all || view === 'Треки') && !tracksFirst}{@render localBlock(all)}{/if}
  {#if (all || view === 'Треки') && results.length}
    <h2>{t('Треки')} {#if all && results.length > 5}<button class="more" onclick={() => (search.tab = 'Треки')}>{t('Показать все')}</button>{/if}</h2>
    <div class="list" class:stale={loading}>
      {#each all ? results.slice(0, 5) : results as t, i (t.ref)}
        <TrackRow searchKey={'track:' + t.ref} track={t} index={i} onplay={() => playTrack(i)} />
      {/each}
    </div>
  {/if}
  {#if (all || view === 'Треки') && tracksFirst}{@render localBlock(all)}{/if}
  {#if ((all && !exactArtist) || view === 'Артисты') && more.artists.length}
    <h2>{t('Артисты')}</h2>
    {@render rowOrGrid(all, artistsTiles)}
  {/if}
  {#if (all || view === 'Альбомы') && more.albums.length}
    <h2>{t('Альбомы')}</h2>
    {@render rowOrGrid(all, albumsTiles)}
  {/if}
  {#if (all || view === 'Плейлисты') && more.playlists.length}
    <h2>{t('Плейлисты')}</h2>
    {@render rowOrGrid(all, playlistsTiles)}
  {/if}
  {#if !all && ((view === 'Треки' && !results.length && !localHits.length) || (view === 'Артисты' && !more.artists.length) || (view === 'Альбомы' && !more.albums.length) || (view === 'Плейлисты' && !more.playlists.length))}
    <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('{what} по запросу «{query}» не нашлись.', { what: t(view), query: search.query.trim() })} />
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
      onclick={() => (searchHistory.add({ kind: 'artist', query: search.query, ref: a.ref, title: a.name, cover_url: a.avatar_url }), openRef(a.ref))}
    />
  {/each}
{/snippet}

{#snippet albumsTiles()}
  {#each more.albums as a (a.ref)}
    <Tile searchKey={'album:' + a.ref} title={a.title} subtitle={a.artist} meta={a.year ? String(a.year) : undefined} image={a.cover_url} icon="disc" onclick={() => (searchHistory.add({ kind: 'album', query: search.query, ref: a.ref, title: a.title, subtitle: a.artist, cover_url: a.cover_url }), openRef(a.ref))} />
  {/each}
{/snippet}

{#snippet playlistsTiles()}
  {#each more.playlists as p (p.ref)}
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
  .list {
    display: flex;
    flex-direction: column;
    transition: opacity var(--fast) var(--ease);
  }
  .list.stale {
    opacity: 0.6;
  }
  .err {
    display: flex;
    flex-direction: column;
    align-items: center;
  }
  .cta {
    height: 38px;
    padding: 0 18px;
    margin-top: -32px;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 700;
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
