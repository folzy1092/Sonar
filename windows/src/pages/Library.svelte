<script lang="ts">
  import { appleCollectionUrl, isCatalogInput } from '../lib/catalog-external'
  import ApplePlaylistFile from '../components/ApplePlaylistFile.svelte'
  import { cascade } from '../lib/cascade'
  import { pop } from '../lib/motion'
  import { hscroll } from '../lib/hscroll'
  import { edges } from '../lib/edges'
  // Медиатека: вкладки Все / Плейлисты / Альбомы /
  // Исполнители без подчёркивания, «Вы вошли как», в одном ряду Любимые, свои плейлисты и плейлисты
  // сервисов («фантомом» — открыть или перенести в Sonar), сохранённые альбомы и исполнители;
  // внизу слева — создать · перенос · обновить. Создание — всплывашка над «+» (только кликом).
  import Icon from '../components/Icon.svelte'
  import NavIcon from '../components/NavIcon.svelte'
  import { playlistMenu } from '../lib/playlist-menu.svelte'
  import CollectionFolders from './CollectionFolders.svelte'
  let showFolders = $state(false)
  import Tile from '../components/Tile.svelte'
  import { api, looksLikeLink, onLocalFilesChanged, onServicesChanged, type Album, type Artist, type ServicePlaylist, type ServicesStatus, type Track } from '../lib/api'
  import { tracksText } from '../lib/format'
  import { library } from '../lib/library.svelte'
  import { openImport } from '../lib/import.svelte'
  import { listShareCode } from '../lib/list-share'
  import { smartLists } from '../lib/smart-lists.svelte'
  import { blankRules } from '../lib/smart'
  import { openRef, router } from '../app/router.svelte'
  import { settingsPanel } from './settings-section.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import AccountsMenu from '../components/AccountsMenu.svelte'
  import { accountRows } from '../lib/accounts'
  import { ACCOUNT_SERVICES, byId, isTrackRef, serviceOf, statusOf, type ServiceId } from '../lib/services'
  import { ICONS } from '../lib/service-icons'
  import { reducedMotion } from '../lib/motion'
  import { cubicOut } from 'svelte/easing'
  import { t } from '../lib/i18n.svelte'
  import { settings } from '../lib/settings.svelte'
  import PinShelf from '../components/PinShelf.svelte'
  import { isTopStyle } from '../app/top-nav'
  import { onDestroy } from 'svelte'
  import { indicator } from '../lib/indicator'
  import ArtistMap from '../app/artist-map/ArtistMap.svelte'
  import MapBanner from '../app/artist-map/MapBanner.svelte'
  import { collage } from '../lib/covers'
  import { offline } from '../lib/offline.svelte'
  import { downloads } from '../lib/downloads.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { readCache, shelfState, writeCache } from '../lib/service-shelf'
  import { groupAlbums, groupArtists, groupId, type OfflineGroup } from '../lib/offline-groups'
  import { offlineListCounts } from '../lib/offline-list-counts'

  const allTabs = ['Все', 'Плейлисты', 'Альбомы', 'Исполнители'] as const
  let tab = $state<(typeof allTabs)[number]>('Все')

  // офлайн: альбомы и исполнители — не каталог сервисов, а группы из того, что играет без сети (OFFLINE.md §6.3)
  let offlinePool = $state<Track[]>([])
  $effect(() => {
    if (!offline.on) return
    void offline.refs
    offline
      .pool()
      .then((p) => (offlinePool = p))
      .catch((e) => console.warn('офлайн: доступное не прочиталось', e))
  })
  const offlineAlbums = $derived(offline.on ? groupAlbums(offlinePool) : [])
  const offlineArtists = $derived(offline.on ? groupArtists(offlinePool) : [])

  let status = $state<ServicesStatus | null>(null)
  let albums = $state<Album[]>([])
  let artists = $state<Artist[]>([])
  // списки сервисов: сохранённые с прошлого раза — сразу, свежие подменяют их по приходе (PACK_1 §7)
  let phantom = $state<Partial<Record<ServiceId, ServicePlaylist[]>>>(readCache() as Partial<Record<ServiceId, ServicePlaylist[]>>)
  /** Какие сервисы уже ответили в этот заход, и какие — ошибкой. */
  let phantomLoaded = $state<Partial<Record<ServiceId, boolean>>>({})
  let phantomFailed = $state<Partial<Record<ServiceId, boolean>>>({})
  let phantomError = $state<string | null>(null)
  /** Статус сервисов уже запрошен (успешно или нет) — дальше не скелет, а ответ. */
  let servicesTried = $state(false)
  let creating = $state(false)
  let writing = $state(false), mounted = true
  onDestroy(() => { mounted = false })
  /** Всплывашка «Перенести по ссылке» (этап 5): любая ссылка на плейлист или альбом → экран импорта. */
  let linking = $state(false)
  let linkText = $state('')
  // ссылка сервиса или Sonar на плейлист / альбом (`/p/<код>`, `sonar://playlist/<код>`)
  const linkOk = $derived(looksLikeLink(linkText) || isCatalogInput(linkText) || listShareCode(linkText) !== null)
  /** Файлы из «Папок с музыкой» (Система → Хранилище): сколько и первые обложки для плитки. */
  let localCount = $state(0)
  let localCovers = $state<string[]>([])
  const hasFolders = $derived(settings.get('storage.music_folders').length > 0)
  let newName = $state('')

  const favRefs = $derived([...library.liked].filter(isTrackRef))
  const favMeta = $derived(
    offline.on ? offline.countText(favRefs.filter((r) => offline.refs.has(r)).length, favRefs.length) : tracksText(favRefs.length),
  )
  /** Офлайн: сколько треков каждого плейлиста играет без сети (id → доступно). Пустые плейлисты прячем. */
  let availIn = $state<Record<string, number>>({})
  const visibleOwn = $derived(library.playlists.filter((p) => !offline.on || (availIn[p.id] ?? 0) > 0))
  const own = $derived(tab === 'Все' ? visibleOwn.filter((p) => !p.hidden) : visibleOwn)
  const smart = $derived(smartLists.list.filter((p) => !offline.on || (availIn[p.id] ?? 0) > 0))
  const metaOf = (id: string, total: number) => (offline.on ? offline.countText(availIn[id] ?? 0, total) : tracksText(total))

  $effect(() => {
    if (!offline.on) return
    const refs = offline.refs
    let live = true
    const ownIds = library.playlists.map((p) => p.id)
    const smartIds = smartLists.list.filter((p) => !p.error).map((p) => p.id)
    void offlineListCounts(
      [...ownIds.map((id) => [id, () => api.playlist(id)] as const), ...smartIds.map((id) => [id, () => api.smartPlaylist(id)] as const)],
      (tracks) => tracks.filter((track) => refs.has(track.ref)).length,
    ).then((counts) => { if (live) availIn = counts })
    return () => { live = false }
  })
  const imported = $derived(new Set(library.playlists.map((p) => p.source_ref).filter(Boolean)))
  /** Исполнители — плитками или картой (переключатель «Список · Карта», запоминается). */
  const artistViews = [
    { id: 'list', label: 'Список' },
    { id: 'map', label: 'Карта' },
  ] as const
  const artistsView = $derived(settings.get('library.artists_view'))
  const showMap = $derived(tab === 'Исполнители' && artistsView === 'map')

  function openMap() {
    tab = 'Исполнители'
    settings.set('library.artists_view', 'map')
  }
  /** Сервисы блока «плейлисты сервисов» по кругу (решение владельца 2026-11-16): клик по названию —
   *  следующий, ряд уезжает свайпом. Сервисы — реализованные из реестра (lib/services). */
  let svc = $state<ServiceId>(ACCOUNT_SERVICES[0].id)
  /** Куда едет свайп: 1 — следующий справа налево. */
  let dir = $state(1)
  const svcInfo = $derived(byId(svc) ?? ACCOUNT_SERVICES[0])
  const svcName = $derived(t(svcInfo.name))
  const svcConnected = $derived(!!statusOf(status, svcInfo)?.connected)
  /** Плейлисты выбранного сервиса, ещё не перенесённые в Sonar (перенесённые уже есть среди своих). */
  const services = $derived((phantom[svc] ?? []).filter((p) => !imported.has(p.ref)))
  const shelf = $derived(
    shelfState({
      statusKnown: !!status || servicesTried,
      connected: svcConnected,
      loaded: !!phantomLoaded[svc],
      shown: services.length,
      failed: !!phantomFailed[svc],
      total: (phantom[svc] ?? []).length,
      libraryReady: library.ready,
    }),
  )

  // ширина текущего названия сервиса: последнее появившееся название задаёт ширину кнопки
  let faceW = $state(0)
  let faceNode: HTMLElement | null = null
  function measureFace(node: HTMLElement) {
    faceNode = node
    const ro = new ResizeObserver(() => {
      if (faceNode === node) faceW = node.offsetWidth
    })
    ro.observe(node)
    return { destroy: () => ro.disconnect() }
  }

  function nextService() {
    const i = ACCOUNT_SERVICES.findIndex((x) => x.id === svc)
    dir = 1
    svc = ACCOUNT_SERVICES[(i + 1) % ACCOUNT_SERVICES.length].id
  }

  /** Смена сервиса снизу вверх (решение владельца 2026-11-16): прежний уходит вверх, следующий
   *  поднимается снизу; «меньше движения» — только прозрачность. */
  function swipe(_n: Element, { out = false } = {}) {
    if (reducedMotion()) return { duration: 160, css: (t: number) => `opacity:${t}` }
    const sign = out ? -dir : dir
    return {
      duration: 420,
      easing: cubicOut,
      css: (t: number, u: number) => `opacity:${t};transform:translateY(${sign * u * 26}px)`,
    }
  }
  const accounts = $derived(accountRows(status))

  /** Первое раскрытие списка аккаунтов: у старых входов дочитываем ссылки на профили (Rust — один раз за запуск). */
  let linksAsked = false
  async function fillLinks() {
    if (linksAsked || offline.on || accounts.every((a) => a.url)) return
    linksAsked = true
    const run = svcRun
    try {
      const next = await api.servicesFillLinks()
      if (run === svcRun) status = next
    } catch {
      // вне приложения или сервис не ответил — строки остаются без ссылок
    }
  }

  async function loadSaved() {
    try {
      ;[albums, artists] = await Promise.all([api.likedCatalog<Album>('album'), api.likedCatalog<Artist>('artist')])
    } catch {
      // вне приложения
    }
  }

  /** Номер захода: ответ старого захода (после «Повторить») не перетирает свежий. */
  let svcRun = 0

  async function loadServices() {
    const run = ++svcRun
    phantomError = null
    // повтор — снова скелет, а не висящая строка ошибки
    phantomLoaded = {}
    phantomFailed = {}
    try {
      const st = await api.servicesStatus()
      if (run !== svcRun) return
      status = st
      // отключённые сервисы — вон из списков и кэша: иначе висели бы плейлисты прошлого аккаунта
      const live = Object.fromEntries(
        Object.entries(phantom).filter(([id]) => {
          const svc = byId(id as ServiceId)
          return !!svc && !!statusOf(st, svc)?.connected
        }),
      )
      if (Object.keys(live).length !== Object.keys(phantom).length) {
        phantom = live
        writeCache(phantom as Record<string, ServicePlaylist[]>)
      }
      // сервисы — параллельно, каждый подменяет свою полку, как только ответил
      await Promise.all(
        ACCOUNT_SERVICES.filter((s) => statusOf(st, s)?.connected).map((s) =>
          api
            .servicePlaylists(s.key)
            .then((list) => {
              if (run !== svcRun) return
              phantom = { ...phantom, [s.id]: list }
              phantomFailed = { ...phantomFailed, [s.id]: false }
              writeCache(phantom as Record<string, ServicePlaylist[]>)
            })
            .catch((e) => {
              if (run !== svcRun) return
              phantomError = String(e)
              phantomFailed = { ...phantomFailed, [s.id]: true }
            })
            .finally(() => {
              if (run === svcRun) phantomLoaded = { ...phantomLoaded, [s.id]: true }
            }),
        ),
      )
    } catch {
      if (run === svcRun) status = null
    } finally {
      if (run === svcRun) servicesTried = true
    }
  }

  function serviceChanged() {
    ++svcRun
    linksAsked = false
    if (status) status = { ...status, yandex: { connected:false, name:null, avatar_url:null } }
    const { ym: _oldYandex, ...rest } = phantom
    phantom = rest
    writeCache(rest as Record<string, ServicePlaylist[]>)
    if (!offline.on) void loadServices()
  }

  $effect(() => {
    library.version
    void loadSaved()
    void smartLists.load()
  })
  void library.load()
  $effect(() => {
    if (!offline.on) void loadServices()
  })

  async function loadLocal() {
    try {
      const list = await api.localTracks()
      localCount = list.length
      localCovers = collage(list)
    } catch {
      // вне приложения
    }
  }
  void loadLocal()

  // «Скачанное» — коллажем из обложек скачанных; перечитать, когда скачали или удалили
  let downloadCovers = $state<string[]>([])
  $effect(() => {
    const have = downloads.refs
    if (!have.size) return
    api
      .offlineTracks()
      .then((list) => (downloadCovers = collage(list.filter((x) => have.has(x.ref)))))
      .catch(() => {})
  })
  onDestroy(onLocalFilesChanged(() => void loadLocal()))
  onDestroy(onServicesChanged(serviceChanged))
  onDestroy(onImportScopeChange(serviceChanged))
  onDestroy(() => { ++svcRun })

  function refresh() {
    void library.load(true)
    void loadSaved()
    if (!offline.on) void loadServices()
    void loadLocal()
  }

  async function create() {
    const name = newName.trim()
    if (!name || writing) return
    writing = true
    try {
      const p = await library.createPlaylist(name)
      if (!mounted || !p || !creating) return
      creating = false
      newName = ''
      if (router.page === 'library') router.go('playlist', p.id)
    } finally { writing = false }
  }

  function openLink() {
    if (!linkOk) return
    const link = linkText.trim()
    linking = false
    linkText = ''
    const code = listShareCode(link)
    if (code) router.go('shared', code)
    else openImport(link)
  }

  /** «Умный плейлист» из окна создания: конструктор правил с уже введённым названием. */
  function createSmart() {
    creating = false
    smartLists.edit({ id: null, name: newName.trim(), rules: blankRules() })
    newName = ''
  }

  function openServices() {
    settingsPanel.show('services')
  }
</script>

<div class="tabs" role="tablist" data-tauri-drag-region>
  {#each allTabs as tb (tb)}
    <button class="tab" class:on={tab === tb} role="tab" aria-selected={tab === tb} onclick={() => (tab = tb)}>{t(tb)}</button>
  {/each}
</div>

{#if offline.on}
  <p class="who"><Icon name="wifiOff" size={15} /> {t('Офлайн: только то, что есть на этом компьютере')}</p>
{:else if accounts.length}
  <p class="who">
    {t('Вы вошли как')}
    <AccountsMenu rows={accounts} onopen={fillLinks} />
  </p>
{:else}
  <p class="who">{t('Свои плейлисты сервисов появятся здесь после входа:')} <button class="link" onclick={openServices}>{t('Настройки → Сервисы')}</button></p>
{/if}

{#snippet phantomTile(p: ServicePlaylist)}
  {@const ps = byId(serviceOf(p.ref)) ?? byId('ym')!}
  {#snippet likeArt()}<span class="svc-like"><SourceIcon service={ps.id} size={ICONS[ps.id]?.likeArtSize ?? 54} mono /></span>{/snippet}
  <Tile
    title={p.title}
    subtitle={p.owner || t(ps.name)}
    meta={p.track_count ? tracksText(p.track_count) : undefined}
    image={p.cover_url}
    icon={p.ref.endsWith('likes') ? 'heart' : 'music'}
    art={p.ref.endsWith('likes') && !p.cover_url ? likeArt : undefined}
    onclick={() => openRef(p.ref)}
    oncontextmenu={(e) => {
      e.preventDefault()
      playlistMenu.open(p, e.clientX, e.clientY)
    }}
  />
{/snippet}

{#snippet smartBadge()}<Icon name="adjustments" size={15} />{/snippet}

{#snippet favArt()}<NavIcon name="heart" active size={44} />{/snippet}

<!-- «Чёлка» и «Вкладки в заголовке»: закрепы — здесь и на Главной (в колонке их нет) -->
{#if tab === 'Все' && isTopStyle(settings.get('tabs.style'))}<PinShelf />{/if}

{#if !offline.on && (tab === 'Все' || (tab === 'Исполнители' && !showMap))}
  <MapBanner imported={imported.size > 0} onopen={openMap} />
{/if}

{#if tab === 'Все' || tab === 'Плейлисты'}
  <section class="block">
    {#if tab === 'Все'}
      <h2>{t('Плейлисты')} <button class="more" aria-label={t('Все плейлисты')} onclick={() => (tab = 'Плейлисты')}><Icon name="chevronRight" size={18} /></button></h2>
    {/if}
    {#if tab === 'Плейлисты'}
      <button class="playlist-btn ghost" onclick={() => showFolders = true}><Icon name="library" size={17} />{t('Папки')}</button>
      {#if showFolders}
        <CollectionFolders lists={[...own.map(p => ({ id:p.id, name:p.name, smart:false })), ...smart.map(p => ({ id:p.id, name:p.name, smart:true }))]}
          onclose={() => showFolders = false} />
      {/if}
    {/if}
    <div class:row={tab === 'Все'} class:grid={tab !== 'Все'} use:cascade={tab} use:hscroll use:edges>
      <Tile
        title={t('Любимые')}
        subtitle={t('Лайкнутые треки')}
        meta={favMeta}
        art={favArt}
        onclick={() => router.go('playlist', 'favorites')}
        oncontextmenu={(e) => {
          e.preventDefault()
          playlistMenu.openFav(e.clientX, e.clientY)
        }}
      />
      <!-- «Скачанное» (IOS_COMPACT §4, В8): скачан хоть один трек — сразу после Любимых; иначе плитки нет -->
      {#if downloads.refs.size > 0}
        <Tile
          title={t('Скачанное')}
          subtitle={t('На этом компьютере, без сети')}
          meta={tracksText(downloads.refs.size)}
          covers={downloadCovers}
          icon="cloudDown"
          onclick={() => router.go('playlist', 'downloads')}
        />
      {/if}
      {#each own as p (p.id)}
        <Tile
          title={p.name}
          subtitle={p.hidden ? t('Скрыт') : 'Sonar'}
          meta={metaOf(p.id, p.track_count)}
          covers={p.covers}
          dim={p.hidden}
          onclick={() => router.go('playlist', p.id)}
          oncontextmenu={(e) => {
            e.preventDefault()
            playlistMenu.openOwn(p, e.clientX, e.clientY)
          }}
        />
      {/each}
      {#each smart as p (p.id)}
        <Tile
          title={p.name}
          subtitle={t('Умный плейлист')}
          meta={p.error ? t('Правила не читаются') : metaOf(p.id, p.track_count)}
          covers={p.covers}
          icon="adjustments"
          badge={smartBadge}
          onclick={() => router.go('playlist', p.id)}
        />
      {/each}
    </div>
  </section>

  <!-- файлы из «Папок с музыкой» (NEXT_PROMPT этап 10): только если папки выбраны или что-то найдено -->
  {#if hasFolders || localCount}
    <section class="block">
      <h2>{t('На этом компьютере')} <button class="more" aria-label={t('Все файлы')} onclick={() => router.go('playlist', 'local')}><Icon name="chevronRight" size={18} /></button></h2>
      <div class="row" use:cascade={tab}>
        <Tile
          title={t('Файлы')}
          subtitle={t('Папки с музыкой')}
          meta={tracksText(localCount)}
          icon="monitor"
          covers={localCovers}
          onclick={() => router.go('playlist', 'local')}
        />
        <Tile title={t('Папки')} subtitle={t('Настройки → Хранилище')} icon="library" ghost onclick={() => settingsPanel.show('system', 'storage')} />
      </div>
    </section>
  {/if}

  <!-- плейлисты сервисов — свой ряд, сервис переключается по кругу кликом по названию; в офлайне их нет -->
  {#if !offline.on}
  <section class="block">
    <h2 class="svc-head">
      <button class="svc press" title={t('Следующий сервис')} onclick={nextService}>
        <!-- ширина названия плавно тянется к новому сервису, а не прыгает (решение владельца 2026-11-17) -->
        <span class="svc-faces" style:width={faceW ? `${faceW}px` : undefined}>
          {#key svc}
            <span class="svc-face" in:swipe out:swipe={{ out: true }} use:measureFace>
              <SourceIcon service={svc} size={20} />
              {svcName}
            </span>
          {/key}
        </span>
        <span class="svc-next"><Icon name="chevronRight" size={18} /></span>
      </button>
    </h2>
    <div class="svc-stage">
      {#key svc}
        <div class="svc-slide" in:swipe out:swipe={{ out: true }}>
          {#if shelf === 'loading'}
            <div class="row" aria-label={t('Загрузка…')}><div class="sk-tile skel"></div><div class="sk-tile skel"></div><div class="sk-tile skel"></div><div class="sk-tile skel"></div></div>
          {:else if shelf === 'error'}
            <p class="hint">{svcInfo.gender === 'f' ? t('{service} не ответила', { service: svcName }) : t('{service} не ответил', { service: svcName })} — <button class="link" onclick={() => void loadServices()}>{t('Повторить')}</button></p>
          {:else if shelf === 'off'}
            <p class="hint">{svcInfo.gender === 'f' ? t('{service} не подключена', { service: svcName }) : t('{service} не подключён', { service: svcName })} — <button class="link" onclick={openServices}>{t('Настройки → Сервисы')}</button></p>
          {:else if shelf === 'list'}
            <div class:row={tab === 'Все'} class:grid={tab !== 'Все'} use:cascade={svc} use:hscroll use:edges>
              {#each services as p (p.ref)}{@render phantomTile(p)}{/each}
            </div>
          {:else if shelf === 'none'}
            <p class="hint">{t('В {service} пока нет плейлистов.', { service: t(svcInfo.nameIn ?? svcInfo.name) })}</p>
          {:else}
            <p class="hint">{t('Все плейлисты {service} уже перенесены в Sonar.', { service: svcName })}</p>
          {/if}
        </div>
      {/key}
    </div>
    {#if phantomError && tab === 'Плейлисты'}<p class="hint err">{phantomError}</p>{/if}
  </section>
  {/if}
{/if}

{#snippet offlineGroups(groups: OfflineGroup<Track>[], round: boolean, empty: string)}
  {#if groups.length}
    <div class:row={tab === 'Все'} class:grid={tab !== 'Все'} use:cascade={tab} use:hscroll use:edges>
      {#each groups as g (g.key)}
        <Tile
          title={g.title}
          subtitle={g.subtitle || undefined}
          meta={tracksText(g.tracks.length)}
          image={g.cover}
          icon={round ? 'user' : 'disc'}
          {round}
          onclick={() => router.go('playlist', groupId(g.kind, g.key))}
        />
      {/each}
    </div>
  {:else}
    <p class="hint">{empty}</p>
  {/if}
{/snippet}

{#if offline.on && (tab === 'Все' || tab === 'Альбомы') && (offlineAlbums.length || tab === 'Альбомы')}
  <section class="block">
    <h2>{t('Альбомы')} {#if tab === 'Все'}<button class="more" aria-label={t('Все альбомы')} onclick={() => (tab = 'Альбомы')}><Icon name="chevronRight" size={18} /></button>{/if}</h2>
    {@render offlineGroups(offlineAlbums, false, t('Офлайн: альбомов на этом компьютере нет'))}
  </section>
{/if}

{#if offline.on && (tab === 'Все' || tab === 'Исполнители') && (offlineArtists.length || tab === 'Исполнители')}
  <section class="block">
    <h2>{t('Исполнители')} {#if tab === 'Все'}<button class="more" aria-label={t('Все исполнители')} onclick={() => (tab = 'Исполнители')}><Icon name="chevronRight" size={18} /></button>{/if}</h2>
    {@render offlineGroups(offlineArtists, true, t('Офлайн: исполнителей на этом компьютере нет'))}
  </section>
{/if}

{#if !offline.on && (tab === 'Все' || tab === 'Альбомы')}
  {#if albums.length || tab === 'Альбомы'}
    <section class="block">
      <h2>{t('Альбомы')} {#if tab === 'Все'}<button class="more" aria-label={t('Все альбомы')} onclick={() => (tab = 'Альбомы')}><Icon name="chevronRight" size={18} /></button>{/if}</h2>
      {#if albums.length}
        <div class:row={tab === 'Все'} class:grid={tab !== 'Все'} use:cascade={tab} use:hscroll use:edges>
          {#each albums as a (a.ref)}
            <Tile title={a.title} subtitle={a.artist} meta={a.year ? String(a.year) : undefined} image={a.cover_url} icon="disc" source={a.ref} onclick={() => openRef(a.ref)} />
          {/each}
        </div>
      {:else}
        <p class="hint">{t('Нажми на сердце на странице альбома — он появится здесь.')}</p>
      {/if}
    </section>
  {/if}
{/if}

{#if !offline.on && (tab === 'Все' || tab === 'Исполнители')}
  <section class="block">
    <h2>
      {t('Исполнители')}
      {#if tab === 'Все'}
        <button class="more" aria-label={t('Все исполнители')} onclick={() => (tab = 'Исполнители')}><Icon name="chevronRight" size={18} /></button>
      {:else}
        <span class="views" role="tablist" use:indicator={{ key: artistsView, kind: 'pill' }}>
          {#each artistViews as v (v.id)}
            <button class:on={artistsView === v.id} role="tab" aria-selected={artistsView === v.id} onclick={() => settings.set('library.artists_view', v.id)}>{t(v.label)}</button>
          {/each}
        </span>
      {/if}
    </h2>
    {#if showMap}
      <ArtistMap />
    {:else if artists.length}
      <div class:row={tab === 'Все'} class:grid={tab !== 'Все'} use:cascade={tab} use:hscroll use:edges>
        {#each artists as a (a.ref)}
          <Tile title={a.name} image={a.avatar_url} icon="user" round onclick={() => openRef(a.ref)} />
        {/each}
      </div>
    {:else}
      <p class="hint">{t('Нажми «Подписаться» на странице исполнителя — он появится здесь.')}</p>
    {/if}
  </section>
{/if}

<div class="dock">
  {#if creating}
    <form class="create" aria-busy={writing} onsubmit={(e) => (e.preventDefault(), create())} in:pop={{ y: 8 }} out:pop={{ y: 8 }}>
      <b>{t('Новый плейлист')}</b>
      <!-- svelte-ignore a11y_autofocus -->
      <input placeholder={t('Название')} bind:value={newName} disabled={writing} autofocus spellcheck="false" onkeydown={(e) => e.key === 'Escape' && (creating = false)} />
      <div class="btns">
        <button type="button" class="ghost" disabled={writing} onclick={() => (creating = false)}>{t('Отмена')}</button>
        <button type="submit" class="primary" disabled={writing || !newName.trim()}>{t('Создать')}</button>
      </div>
      <button type="button" class="smart" disabled={writing} onclick={createSmart}><Icon name="adjustments" size={15} /> {t('Умный плейлист — по правилам')}</button>
    </form>
  {/if}
  {#if linking}
    <div class="create link-form" in:pop={{ y: 8 }} out:pop={{ y: 8 }}>
    <form class="link-fields" onsubmit={(e) => (e.preventDefault(), openLink())}>
      <b>{t('Перенести по ссылке')}</b>
      <small>{t('Плейлист или альбом Spotify, YouTube Music, Яндекса, SoundCloud или Apple Music — Sonar найдёт треки в твоих сервисах.')}</small>
      <!-- svelte-ignore a11y_autofocus -->
      <input placeholder="https://…" bind:value={linkText} autofocus spellcheck="false" onkeydown={(e) => e.key === 'Escape' && (linking = false)} />
      <div class="btns">
        <button type="button" class="ghost" onclick={() => (linking = false)}>{t('Отмена')}</button>
        <button type="submit" class="primary" disabled={!linkOk}>{appleCollectionUrl(linkText) ? t('Проверить доступность') : t('Перенести')}</button>
      </div>
    </form>
    <ApplePlaylistFile />
    </div>
  {/if}
  <div class="actions">
    <button class:on={creating} disabled={writing} aria-label={t('Создать плейлист')} title={t('Создать плейлист')} onclick={() => ((creating = !creating), (linking = false))}><NavIcon name="add" size={18} /></button>
    {#if !offline.on}
      <button class:on={linking} disabled={writing} aria-label={t('Перенести по ссылке')} title={t('Перенести по ссылке')} onclick={() => ((linking = !linking), (creating = false))}><Icon name="link" size={18} /></button>
      <button aria-label={t('Перенос плейлистов сервисов')} title={t('Перенос плейлистов сервисов')} onclick={() => (tab = 'Плейлисты')}><NavIcon name="transfer" size={18} /></button>
    {/if}
    <button aria-label={t('список::Обновить')} title={t('список::Обновить')} onclick={refresh}><NavIcon name="refresh" size={18} /></button>
  </div>
</div>

<style>
  .tabs {
    display: flex;
    align-items: center;
    gap: 18px;
    min-height: 40px;
    padding-right: 150px;
  }
  .tab {
    font-family: var(--font-display);
    font-size: calc(var(--fs-h1) * var(--fs, 1));
    font-weight: 800;
    letter-spacing: -0.02em;
    color: var(--text-3);
    transition: color var(--fast) var(--ease);
  }
  .tab:hover {
    color: var(--text-2);
  }
  .tab.on {
    color: var(--text);
  }
  .who {
    display: flex;
    align-items: center;
    gap: 10px;
    margin: 12px 0 0;
    color: var(--text-2);
    font-size: calc(16px * var(--fs, 1));
  }
  .link {
    color: var(--text);
    text-decoration: underline;
    text-underline-offset: 2px;
  }
  .block {
    margin-top: 28px;
  }
  .svc {
    position: relative;
    overflow: hidden;
    display: inline-grid;
    grid-template-columns: auto auto;
    align-items: center;
    gap: 6px;
    margin-left: -10px;
    padding: 4px 10px;
    border-radius: 14px;
    font: inherit;
    overflow: hidden;
    transition: background var(--fast) var(--ease);
  }
  .svc:hover {
    background: var(--hover);
  }
  .svc-faces {
    display: grid;
    justify-items: start;
    transition: width 0.36s cubic-bezier(0.22, 1, 0.36, 1);
  }
  .svc-face {
    grid-area: 1 / 1;
    display: inline-flex;
    align-items: center;
    gap: 10px;
    white-space: nowrap;
  }
  .svc-next {
    grid-column: 2;
    display: grid;
    color: var(--text-3);
    transition:
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .svc:hover .svc-next {
    color: var(--text);
    transform: translateX(2px);
  }
  /* старый и новый ряд стоят в одной клетке, пока один уезжает, а другой въезжает */
  .svc-stage {
    display: grid;
  }
  .svc-slide {
    grid-area: 1 / 1;
    min-width: 0;
  }
  .sk-tile {
    width: 160px;
    height: 200px;
    flex: none;
    border-radius: var(--radius-l);
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: calc(24px * var(--fs, 1));
    font-weight: 800;
    margin-bottom: 14px;
  }
  .more {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    flex: none;
    border-radius: 6px;
    color: var(--text-3);
  }
  .views {
    display: inline-flex;
    margin-left: auto;
    padding: 3px;
    border-radius: 999px;
    border: 1px solid var(--border);
  }
  .views :global(.tab-ind.pill) {
    background: var(--surface-3);
  }
  .views button {
    height: 28px;
    padding: 0 14px;
    border-radius: 999px;
    font-family: var(--font);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    letter-spacing: 0;
    color: var(--text-3);
    transition: color var(--fast) var(--ease), transform var(--fast) var(--ease);
  }
  .views button:hover {
    color: var(--text-2);
  }
  .views button.on {
    color: var(--text);
  }
  .views button:active {
    transform: scale(0.95);
  }
  .more:hover,
  .more:focus-visible {
    color: var(--text);
  }
  .row {
    --fade: 64px;
    display: flex;
    gap: 18px;
    overflow-x: auto;
    padding-bottom: 4px;
    scrollbar-width: none;
  }
  .row::-webkit-scrollbar {
    display: none;
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 18px;
  }
  .grid :global(.tile) {
    width: auto;
  }
  .dock {
    position: relative;
    display: inline-block;
    margin-top: 32px;
  }
  .create {
    position: absolute;
    left: 0;
    bottom: calc(100% + 8px);
    z-index: 5;
    display: flex;
    flex-direction: column;
    gap: 10px;
    width: 260px;
    padding: 14px;
    border-radius: var(--radius-l);
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.45);
    transform-origin: bottom left;
  }
  .create b {
    font-size: calc(14px * var(--fs, 1));
  }
  .link-fields { display: contents; }
  .link-form {
    width: 320px;
  }
  .create small {
    margin-top: -4px;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.35;
  }
  .create input {
    height: 36px;
    padding: 0 12px;
    border-radius: var(--radius-s);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    outline: none;
    user-select: text;
    transition: border-color var(--fast) var(--ease);
  }
  .create input:focus {
    border-color: var(--border-strong);
  }
  .btns {
    display: flex;
    justify-content: flex-end;
    gap: 6px;
  }
  .btns button {
    height: 32px;
    padding: 0 14px;
    border-radius: 10px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .btns button:active:not(:disabled) {
    transform: scale(0.96);
  }
  .ghost {
    color: var(--text-2);
  }
  .ghost:hover {
    background: var(--hover);
    color: var(--text);
  }
  .primary {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .primary:disabled {
    opacity: 0.4;
  }
  .smart {
    display: flex;
    align-items: center;
    gap: 8px;
    height: 34px;
    padding: 0 12px;
    border-radius: 10px;
    border: 1px dashed var(--border-strong);
    color: var(--text-2);
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .smart:hover {
    background: var(--hover);
    color: var(--text);
  }
  .smart :global(svg) {
    color: var(--accent);
  }
  .hint {
    margin: -6px 0 12px;
    color: var(--text-3);
  }
  .err {
    color: var(--danger);
  }
  .actions {
    display: inline-flex;
    gap: 2px;
    padding: 4px;
    border-radius: var(--radius-m);
    background: var(--plate);
  }
  .actions button {
    display: grid;
    place-items: center;
    width: 32px;
    height: 32px;
    border-radius: 9px;
    color: var(--text-3);
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .actions button:hover,
  .actions button.on {
    color: var(--text);
    background: var(--hover);
  }
  .actions button:active {
    transform: scale(0.9);
  }
  /* «Лайки SoundCloud» / «Мне нравится» — знак сервиса цветом темы, как сердце «Любимых» */
  .svc-like {
    display: grid;
    color: var(--accent);
    transition: color 0.6s var(--ease);
  }
</style>
