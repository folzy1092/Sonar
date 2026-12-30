<script lang="ts">
  import SavePlaylist from '../components/SavePlaylist.svelte'
  import { playlistRows } from '../player/playlist-queue'
  import ScrollStick from '../components/ScrollStick.svelte'
  import { growLimit, LIST_WINDOW } from '../lib/list-window'
  import { nearEnd } from '../lib/near-end'
  // Плейлист / Любимые (pc/Screenshot_28). Параметр роутера:
  //   favorites — свои лайки; pl_… — плейлист Sonar (правка, скрыть, удалить, порядок перетаскиванием);
  //   scpl:… / ympl:… — плейлист сервиса «фантомом», с кнопкой ⊕ «В мои плейлисты» (COMMUNITY Э10);
  //   local — файлы из «Папок с музыкой» (Система → Хранилище), обновляется сам после скана.
  import LibraryBatch from './LibraryBatch.svelte'
  import { removedTracks } from '../lib/removed-tracks.svelte'
  import { playlistMenu, type PlaylistPageActions } from '../lib/playlist-menu.svelte'
  import CollectionHeader from '../components/CollectionHeader.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import SelectBar from '../components/SelectBar.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import { api, errorText, onLocalFilesChanged, onServicesChanged, type ListTrack, type Playlist, type Track } from '../lib/api'
  import { adderOf, isCollab, isOwner } from '../lib/collab'
  import { account } from '../lib/account.svelte'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
  import { FREE_ROWS, ordinaryAccess } from '../lib/playlist-access'
  import { confirm } from '../lib/confirm.svelte'
  import { durationText, tracksText } from '../lib/format'
  import { library } from '../lib/library.svelte'
  import { openImport } from '../lib/import.svelte'
  import { toast } from '../lib/toast.svelte'
  import { router } from '../app/router.svelte'
  import { player } from '../player/player.svelte'
  import { t } from '../lib/i18n.svelte'
  import { byId, playlistWebUrl, serviceOf } from '../lib/services'
  import { pickSelected, rangeKeys, selKey, shareText, toggleKey } from '../lib/track-select'
  import { listShareBody, listShareSource } from '../lib/list-share'
  import { shareList } from '../lib/list-share-action'
  import { settingsPanel } from './settings-section.svelte'
  import { onDestroy, tick, untrack } from 'svelte'
  import { PixelCollage } from '../lib/pixel-collage.svelte'
  import { offline } from '../lib/offline.svelte'
  import { downloads } from '../lib/downloads.svelte'
  import { findGroup, parseGroupId } from '../lib/offline-groups'
  import { trackBackfill } from '../lib/track-backfill-run'
  import { mergeMissing } from '../lib/track-backfill'
  import RefreshButton from '../components/RefreshButton.svelte'
  import { addedKeys, freshIn } from '../lib/fresh-rows'
  import { onImportScopeChange } from '../lib/import-scope'
  import { importStamp, removeOwnedList, saveToMine } from '../lib/save-mine.svelte'

  const id = router.param ?? 'favorites'
  /** `offline` — альбом или исполнитель из доступного без сети (lib/offline-groups.ts): локальный список, без сети. */
  const group = parseGroupId(id)
  /** `downloads` — «Скачанное» (IOS_COMPACT §4): скачанные треки из `pinned`, играют без сети. */
  const kind: 'favorites' | 'own' | 'service' | 'local' | 'offline' | 'downloads' = group
    ? 'offline'
    : id === 'favorites'
      ? 'favorites'
      : id === 'local'
        ? 'local'
        : id === 'downloads'
          ? 'downloads'
          : id.startsWith('pl_')
            ? 'own'
            : 'service'

  let title = $state('')
  /** Заголовок на экране: «Любимые» и «На этом компьютере» переводятся на лету, остальное — как есть. */
  const heading = $derived(
    kind === 'favorites' ? t('Любимые') : kind === 'local' ? t('На этом компьютере') : kind === 'downloads' ? t('Скачанное') : title,
  )
  let owner = $state('')
  const pc = new PixelCollage()
  const covers = $derived(pc.covers)
  let image = $state<string | null>(null)
  let hidden = $state(false)
  /** Участники совместного плейлиста (с сервером); обычный — пусто. */
  let members = $state<Pick<Playlist, 'owner' | 'collaborators'>>({ owner: null, collaborators: [] })
  let items = $state<(Track & Partial<ListTrack>)[]>([])
  let loading = $state(true)
  let error = $state<string | null>(null)

  const sorts = [
    { id: 'custom', label: kind === 'favorites' ? 'Сначала новые' : kind === 'local' ? 'По исполнителю' : 'По порядку' },
    { id: 'title', label: 'По названию' },
    { id: 'artist', label: 'По исполнителю' },
    { id: 'duration', label: 'По длительности' },
  ] as const
  let sortIdx = $state(0)
  let filter = $state('')
  let editing = $state(false)
  let newName = $state('')
  let ownHeader = $state.raw<Playlist | null>(null)
  let confirmDelete = $state.raw<{ list: Playlist; stamp: string } | null>(null)
  let deleting = $state(false)
  let importing = $state(false)

  const sort = $derived(sorts[sortIdx])
  const access = $derived(kind === 'own' ? ordinaryAccess(members, items, myQuotasOn()) : null)
  /** В офлайне — только то, что играет без сети (OFFLINE.md §6: недоступное скрыто, не серое). */
  const avail = $derived(offline.only(items))
  const visible = $derived.by(() => {
    const q = filter.trim().toLowerCase()
    let list = q ? avail.filter((t) => `${t.title} ${t.artist}`.toLowerCase().includes(q)) : avail.slice()
    if (sort.id === 'title') list.sort((a, b) => a.title.localeCompare(b.title, 'ru'))
    else if (sort.id === 'artist') list.sort((a, b) => a.artist.localeCompare(b.artist, 'ru'))
    else if (sort.id === 'duration') list.sort((a, b) => a.duration_ms - b.duration_ms)
    return list
  })
  // При сортировке отмеченного не сужать уже раскрытое окно до первых 60 строк.
  let limit = $state(LIST_WINDOW)
  $effect.pre(() => {
    void filter
    limit = LIST_WINDOW
  })
  const shown = $derived(visible.length > limit ? visible.slice(0, limit) : visible)
  const total = $derived(avail.reduce((s, t) => s + t.duration_ms, 0))
  const countMeta = $derived(offline.on ? offline.countText(avail.length, items.length) : tracksText(items.length))
  const context = kind === 'favorites' ? 'favorites' : kind === 'local' ? 'local' : kind === 'offline' ? 'offline' : kind === 'downloads' ? 'downloads' : `playlist:${id}`
  const headIcon = kind === 'favorites' ? 'heart' : kind === 'local' ? 'monitor' : kind === 'downloads' ? 'cloudDown' : kind === 'offline' ? (group?.kind === 'artist' ? 'user' : 'disc') : 'music'
  // в офлайне часть треков скрыта — индексы на экране не совпадают с плейлистом, порядок не трогаем
  let reordering = $state(false)

  async function clearDownloads() {
    const usage = await api.storageUsage().catch(() => null)
    if (usage && (await downloads.clear(usage.downloaded, usage.downloaded_bytes))) router.back()
  }

  let serviceStamp = '', serviceRequest = 0
  function invalidateServicePage() {
    serviceRequest++
    serviceStamp = title = owner = ''
    image = null
    items = []
    loading = false
    error = t('Аккаунт изменился. Начни перенос заново.')
  }
  if (kind === 'service') onDestroy(onImportScopeChange(invalidateServicePage))
  if (kind === 'service' && id.startsWith('ympl:')) onDestroy(onServicesChanged(invalidateServicePage))

  async function readService(refreshing = false) {
    const stamp = importStamp(), request = ++serviceRequest
    const current = () => request === serviceRequest && stamp === importStamp()
    try {
      const page = await api.servicePlaylist(id, stamp)
      if (!current()) return false
      serviceStamp = stamp
      title = page.playlist.title
      owner = page.playlist.owner
      image = page.playlist.cover_url
      items = page.tracks
      error = null
      return true
    } catch (e) {
      if (!current()) return false
      if (refreshing) throw e
      error = errorText(e, 'list')
      return false
    } finally {
      if (request === serviceRequest) {
        loading = false
        if (stamp !== importStamp()) error = t('Аккаунт изменился. Начни перенос заново.')
      }
    }
  }

  let latestLoad = Promise.resolve()
  let ownRequest = 0
  let ownRevision = $state(-1)
  let scopeRevision = $state(0)
  const sourceReady = $derived(kind !== 'own' || (!reordering && ownRevision === library.version))
  const canReorder = $derived(kind === 'own' && sourceReady && sort.id === 'custom' && !filter.trim() && !offline.on)
  if (kind === 'own') {
    onDestroy(onLibraryScopeChange(changed => {
      ownRequest++
      ownHeader = confirmDelete = null
      ownRevision = -1
      closeSelect()
      if (changed) {
        items = []
        title = ''
        pc.set([])
      }
      scopeRevision++
    }))
    onDestroy(() => { ownRequest = -1; ownRevision = -1 })
  }

  async function load() {
    error = null
    // плейлист сервиса — только из сети (OFFLINE.md §5.1)
    if (kind === 'service' && offline.on) {
      loading = false
      return
    }
    if (kind === 'service') {
      await readService()
      return
    }
    const request = kind === 'own' ? ++ownRequest : 0
    const revision = library.version
    const current = () => kind !== 'own' || (request === ownRequest && revision === library.version)
    try {
      if (kind === 'favorites') {
        items = await api.favorites()
        pc.set([], [])
        // у перенесённых нет обложки и длительности — добиваем лениво (NOW_ACCURACY_PROMPT §2)
        trackBackfill.enqueue(items)
      } else if (kind === 'local') {
        items = await api.localTracks()
        pc.set(items)
      } else if (kind === 'downloads') {
        const have = downloads.refs
        items = (await api.offlineTracks()).filter((x) => have.has(x.ref))
        pc.set(items)
      } else if (kind === 'offline') {
        const found = findGroup(await offline.pool(), id)
        title = found?.title ?? ''
        owner = found?.subtitle ?? ''
        items = found?.tracks ?? []
        pc.set(items)
      } else if (kind === 'own') {
        const p = await api.playlist(id)
        if (!current() || p.id !== id) return
        ownRevision = revision
        ownHeader = { ...p, tracks: null }
        title = p.name
        hidden = p.hidden
        members = { owner: p.owner, collaborators: p.collaborators }
        items = p.tracks ?? []
        // обложки с сервера — сразу, потом сверка по картинкам, если треки пришли
        pc.set(items, p.covers)
      }
    } catch (e) {
      if (current()) error = errorText(e, 'list')
    } finally {
      if (current()) loading = false
    }
  }

  // своё — перечитываем после любой правки медиатеки (лайк, «Убрать из плейлиста» в меню)
  $effect(() => {
    if (kind === 'service') return
    library.version
    void scopeRevision
    // офлайн-группа — заново, когда кэш докачал или вытеснил трек
    if (kind === 'offline') void offline.refs
    // «Скачанное» — заново, когда трек докачался или удалён
    if (kind === 'downloads') void downloads.refs
    latestLoad = load()
  })
  $effect(() => {
    if (kind === 'service' && !offline.on) void load()
  })
  // свежие обложки и длительности — в список на экране, без перечитывания (`library.version` не трогаем)
  onDestroy(
    trackBackfill.subscribe((fresh) => {
      const byRef = new Map(fresh.map((f) => [f.ref, f]))
      const next = items.map((it) => {
        const f = byRef.get(it.ref)
        return f ? mergeMissing(it, f) : it
      })
      if (next.some((it, i) => it !== items[i])) items = next
    }),
  )
  // локальные — заново после скана папок (новый файл, правка тегов, удаление)
  if (kind === 'local') onDestroy(onLocalFilesChanged(() => void load()))

  const playable = $derived(sourceReady ? (access?.queue(visible) ?? visible) : [])
  let repairing = $state(false)
  const broken = $derived(sourceReady && (kind === 'own' || kind === 'favorites')
    ? items.filter(row => row.ref.startsWith('sc:') && removedTracks.refs.has(row.ref)) : [])
  const repairable = $derived(access?.queue(broken) ?? broken)
  const brokenCount = $derived(new Set(broken.map(row=>row.ref)).size)
  let pageActions = $state.raw<PlaylistPageActions | null>(null)
  onDestroy(() => {
    if (pageActions && playlistMenu.pageActions === pageActions) playlistMenu.close()
    pageActions = null
  })
  function openMenu(anchor: HTMLElement) {
    if (playlistMenu.pageActions?.anchor === anchor) return playlistMenu.close()
    if (!sourceReady || (kind !== 'favorites' && !ownHeader)) return
    const scope = captureLibraryScope(), routeKey = router.key
    const current = () => scope() && router.key === routeKey && anchor.isConnected && !selecting
    const repairState = () => ({
      count: current() ? brokenCount : 0,
      disabledReason: !repairable.length ? t('За лимитом этого плейлиста') : offline.on ? t('Недоступно в офлайне') : '',
    })
    pageActions = { anchor, repairState, repair: () => {
      const state = repairState()
      if (state.count && !state.disabledReason) repairing = true
    } }
    const r = anchor.getBoundingClientRect()
    if (kind === 'favorites') playlistMenu.openFav(r.right - 260, r.bottom + 4, pageActions)
    else if (ownHeader) playlistMenu.openOwn(ownHeader, r.right - 260, r.bottom + 4, pageActions)
  }
  const limited = $derived(access && access.playableCount < items.length)
  const onlyLocked = $derived(sourceReady && limited && visible.length > 0 && !playable.length)
  const limitNote = $derived(limited ? t('В этом плейлисте можно слушать первые {n} треков', { n: FREE_ROWS }) : '')
  const resumeHere = $derived(!access || !player.current ||
    playable.some(x => x.item_id === (player.current as Partial<ListTrack>).item_id && x.ref === player.current?.ref))

  function rowReady(row: Track & Partial<ListTrack>) {
    return sourceReady && visible.includes(row) && (!access || access.allows(row.item_id))
  }
  function play(row?: Track & Partial<ListTrack>) {
    const index = row === undefined ? 0 : playable.indexOf(row)
    if (index < 0 || !playable.length) return
    player.playList(playable, index, context, heading)
  }

  async function removeRows(rows: (Track & Partial<ListTrack>)[]) {
    if (!sourceReady || !rows.length || rows.some(row => !row.item_id)) return
    const current = captureLibraryScope()
    const index = shown.indexOf(rows[0])
    const count = await library.removeFromPlaylist(id, rows.map(row => row.item_id!))
    if (!count || !current()) return
    closeSelect()
    await tick()
    // Перечитывание списка может завершиться уже после обновления счётчика медиатеки.
    if (!sourceReady) await latestLoad
    await tick()
    if (!current() || !sourceReady || index < 0) return
    const targets = tracksEl?.querySelectorAll<HTMLElement>('[data-track-row]')
    targets?.[Math.min(index, targets.length - 1)]?.focus({ preventScroll: true })
  }

  async function removeRow(row: Track & Partial<ListTrack>) {
    const key = row.item_id
    const current = captureLibraryScope()
    if (!key || !await confirm.ask({
      title: t('Убрать из плейлиста'), text: row.title, yes: t('Убрать'), no: t('Отмена'), danger: true,
    })) return
    if (current() && items.includes(row)) await removeRows([row])
  }

  /** Ключ строки — как у `{#each}` списка. */
  const rowKey = (x: Track & Partial<ListTrack>, i: number) => x.item_id ?? x.ref + i
  /** Строки, которых не было до «Обновить», — встают каскадом; остальные стоят на месте. */
  let fresh = $state.raw<ReadonlyMap<string, number>>(new Map())
  /** «Обновить» / F5 (COMMUNITY Э9): плейлист сервиса — заново из сервиса, свой — обмен синком сейчас (правки с других
   *  устройств) и перечитать. Старый список виден до подмены; не вышло — тост кнопки, список остаётся. */
  async function refresh() {
    const before = items.map(rowKey)
    if (kind === 'service') {
      if (!await readService(true)) return
    } else {
      // синк мог не пройти (сервер не ответил) — это не повод для тоста: перечитываем своё; тост — только если не
      // прочиталось само
      await api.syncNow().catch(() => null)
      await load()
      if (error) throw new Error(error)
    }
    fresh = addedKeys(before, items.map(rowKey))
  }

  async function rename() {
    const name = newName.trim()
    editing = false
    if (!name || name === title) return
    try {
      await api.updatePlaylist(id, { name })
      title = name
      await library.refreshPlaylists()
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async function toggleHidden() {
    try {
      await api.updatePlaylist(id, { hidden: !hidden })
      hidden = !hidden
      toast.show(hidden ? t('Плейлист скрыт из «Все»') : t('Плейлист снова виден'))
      await library.refreshPlaylists()
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async function remove() {
    if (!ownHeader || deleting) return
    if (!confirmDelete) {
      confirmDelete = { list: ownHeader, stamp: importStamp() }
      return
    }
    const review = confirmDelete
    deleting = true
    try {
      if (await removeOwnedList(review.list, review.stamp) && router.page === 'playlist' && router.param === review.list.id) router.back()
    } finally { deleting = false; confirmDelete = null }
  }

  /** ⊕ «В мои плейлисты» (COMMUNITY Э10): сервис — копия с памятью источника, свой — новая копия «(копия)». */
  async function saveMine() {
    importing = true
    try {
      const list = { name: title, tracks: $state.snapshot(items) as Track[] }
      await saveToMine(kind === 'service' ? { ...list, source: id, scopeToken: serviceStamp } : list)
    } finally {
      importing = false
    }
  }

  // ——— перетаскивание (только свой плейлист, порядок «По порядку», без поиска) ———
  let dragFrom = $state<string | null>(null)
  let dragOver = $state<number | null>(null)

  async function drop(key: string) {
    const from = items.findIndex(row => row.item_id === dragFrom)
    const to = items.findIndex(row => row.item_id === key)
    dragFrom = dragOver = null
    if (selecting || !canReorder || from < 0 || to < 0 || from === to) return
    const current = captureLibraryScope()
    const revision = library.version
    const next = items.slice()
    const [moved] = next.splice(from, 1)
    next.splice(to, 0, moved)
    // Доступность меняется только после записи нового порядка.
    reordering = true
    try {
      await api.reorderPlaylist(id, next.map((t) => t.item_id!))
      if (current() && library.version === revision) items = next
    } catch (e) {
      if (current()) {
        toast.show(errorText(e))
        await load()
      }
    } finally {
      reordering = false
    }
  }
  let tracksEl: HTMLDivElement | undefined = $state()

  // ——— режим выбора треков (кнопка «Выбрать треки»; панель — components/SelectBar.svelte) ———
  let selecting = $state(false)
  let picked = $state(new Set<string>())
  let selectionTools: ReturnType<typeof SelectBar> | undefined
  /** После смены порядка диапазон по Shift начинается с того же вхождения. */
  let anchor: string | null = null
  /** Отмечено и видно на экране: отметки, которые скрыл поиск, в действия не попадают. */
  const selected = $derived(pickSelected(visible, picked))

  // перечитали список (убрали, лайк снят) — отметки пропавших строк сбрасываем
  $effect(() => {
    const alive = new Set(items.map(selKey))
    untrack(() => {
      if ([...picked].some((k) => !alive.has(k))) picked = new Set([...picked].filter((k) => alive.has(k)))
    })
  })

  function closeSelect() {
    selecting = false
    picked = new Set()
    anchor = null
  }

  function selectAll() {
    picked = new Set(visible.map(selKey))
  }

  function pickRow(key: string, shift: boolean) {
    const keys = visible.map(selKey)
    const at = keys.indexOf(key)
    if (at === -1) return
    const from = shift && anchor !== null ? keys.indexOf(anchor) : -1
    if (from !== -1) picked = new Set([...picked, ...rangeKeys(keys, from, at)])
    else picked = toggleKey(picked, key)
    anchor = key
  }

  async function cycleSort() {
    const top = tracksEl?.scrollTop
    sortIdx = (sortIdx + 1) % sorts.length
    if (!selecting) { limit = LIST_WINDOW; return }
    await tick()
    if (tracksEl && top !== undefined) tracksEl.scrollTop = top
  }

  async function removeSelected() {
    const list = selected
    if (!list.length) return
    if (kind === 'favorites') {
      const n = await library.unlikeAll(list)
      toast.show(t('Убрано {tracks}', { tracks: tracksText(n) }))
    } else if (kind === 'own') {
      return removeRows(list)
    }
    closeSelect()
  }

  /** «Поделиться»: у плейлиста сервиса — его ссылка; свой и Любимые — страница `try-sonar.ru/p/<код>` (PACK_2 §7),
   *  без входа или в офлайне — текст «Артист — Название». */
  async function share() {
    if ((kind === 'own' || kind === 'favorites') && account.signedIn && !offline.on) {
      return shareList(listShareBody('playlist', heading, items, { playlistId: kind === 'own' ? id : null }), kind === 'own' ? listShareSource(id) ?? undefined : undefined)
    }
    const url = kind === 'service' ? playlistWebUrl(id) : null
    try {
      await navigator.clipboard.writeText(url ?? shareText(heading, avail))
      toast.show(url ? t('Ссылка скопирована') : t('Список треков скопирован'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }
</script>

{#snippet selectionBar()}
  <SelectBar
    bind:this={selectionTools}
    sortLabel={t('Сортировка: {sort}', { sort: t(sort.label) })}
    onsort={cycleSort}
    tracks={sourceReady ? selected : []}
    playable={sourceReady ? (access?.queue(selected) ?? selected) : []}
    total={visible.length}
    title={heading}
    removable={kind === 'favorites' ? 'favorites' : kind === 'own' ? 'playlist' : null}
    fromPlaylist={kind === 'own' ? id : undefined}
    dupesId={kind === 'favorites' || kind === 'own' ? id : undefined}
    canLike={kind !== 'favorites'}
    canDownload={kind !== 'local'}
    onall={selectAll}
    onnone={() => { picked = new Set(); anchor = null }}
    onclose={closeSelect}
    onremove={removeSelected}
  />
{/snippet}

<CollectionHeader
  title={heading}
  {image}
  {covers}
  icon={headIcon}
  meta={loading ? '' : `${countMeta}${avail.length ? `, ${durationText(total)}` : ''}`}
  context={sourceReady && resumeHere ? context : null}
  disabled={!playable.length}
  disabledReason={onlyLocked ? t('За лимитом этого плейлиста') : undefined}
  onplay={() => play()}
  onshuffle={() => playable.length && player.playShuffled(playable, context, heading)}
  onqueue={() => playable.length && player.addToQueue(playlistRows(playable, kind === 'own' ? id : undefined), false)}
  selection={selecting ? selectionBar : undefined}
>
  {#snippet subtitle()}
    {#if limitNote}{limitNote}
    {:else if kind === 'favorites'}{t('Лайкнутые треки')}
    {:else if kind === 'local'}{t('Папки с музыкой')}
    {:else if kind === 'downloads'}{t('На этом компьютере, без сети')}
    {:else if kind === 'offline'}{owner ? `${owner} · ` : ''}{group?.kind === 'artist' ? t('Исполнитель · офлайн') : t('Альбом · офлайн')}
    {:else if kind === 'own'}{t('Плейлист Sonar')}{#if isCollab(members)} · <span class="collab" title={[members.owner, ...members.collaborators].map((m) => m?.display_name || m?.username).filter(Boolean).join(', ')}>{t('Совместный')}</span>{/if}{#if hidden} · {t('скрыт')}{/if}
    {:else}{owner ? `${owner} · ` : ''}{t(byId(serviceOf(id))?.name ?? 'Яндекс Музыка')}{/if}
  {/snippet}
  {#snippet actions()}
    {#if kind === 'service' || kind === 'own'}
      <RefreshButton onrefresh={refresh} />
    {/if}
    {#if kind === 'downloads' && items.length}
      <!-- «Удалить скачанное» (IOS_COMPACT §4 = Э7): подтверждение со счётом треков и местом -->
      <button class="tool" onclick={clearDownloads}><Icon name="trash" size={16} /> {t('Удалить скачанное')}</button>
    {/if}
    {#if kind === 'own'}
      <button class="tool plain" aria-label={t('Сделать копию')} title={t('Сделать копию')} disabled={importing || !items.length} onclick={saveMine}>
        <Icon name="addCircle" size={16} />
      </button>
    {/if}
    {#if kind === 'service'}
      <SavePlaylist source={id} disabled={importing || !items.length} save={saveMine} />
      <!-- сервис без своего потока (Spotify): можно сразу подобрать пары в играющих сервисах (этап 5) -->
      {#if !byId(serviceOf(id))?.caps.stream}
        <button class="tool" disabled={!items.length} onclick={() => openImport(id)}>
          <Icon name="link" size={16} /> {t('Перенести с подбором')}
        </button>
      {/if}
    {:else if kind === 'local'}
      <button class="tool" onclick={() => settingsPanel.show('system', 'storage')}>
        <Icon name="library" size={16} /> {t('Папки')}
      </button>
    {/if}
  {/snippet}
  {#snippet tools()}
    <!-- участник совместного: переименовать, скрыть, удалить — только владелец (сервер откатит правку участника) -->
    {#if kind === 'own' && isOwner(members, account.user?.username)}
      {#if editing}
        <form class="rename" onsubmit={(e) => (e.preventDefault(), rename())}>
          <!-- svelte-ignore a11y_autofocus -->
          <input bind:value={newName} autofocus spellcheck="false" onkeydown={(e) => e.key === 'Escape' && (editing = false)} />
          <button class="tool" type="submit">{t('Сохранить')}</button>
        </form>
      {:else}
        <button class="tool plain" aria-label={t('Переименовать')} title={t('Переименовать')} onclick={() => ((newName = title), (editing = true))}><Icon name="pencil" size={16} /></button>
      {/if}
      <button class="tool plain" aria-label={hidden ? t('Показать') : t('Скрыть')} title={hidden ? t('Показать в «Все»') : t('Скрыть из «Все»')} onclick={toggleHidden}>
        <Icon name={hidden ? 'eye' : 'eyeOff'} size={16} />
      </button>
      <button class="tool plain" class:danger={confirmDelete} title={t('Удалить плейлист')} disabled={deleting || !ownHeader} onclick={remove} onblur={() => (confirmDelete = null)}>
        <Icon name="trash" size={16} />{#if confirmDelete} {t('Удалить?')}{/if}
      </button>
    {/if}
    {#if sourceReady && (kind === 'favorites' || (kind === 'own' && ownHeader))}
      <button class="tool plain" aria-label={t('Меню плейлиста')} title={t('Меню плейлиста')} aria-haspopup="menu"
        aria-expanded={!!pageActions && playlistMenu.pageActions === pageActions} onclick={(e) => openMenu(e.currentTarget)}>
        <Icon name="dots" size={18} />
      </button>
    {/if}
    <button class="tool plain" aria-label={t('Выбрать треки')} title={t('Выбрать треки')} disabled={!items.length} onclick={() => (selecting = true)}>
      <Icon name="listCheck" size={16} />
    </button>
    <button class="tool plain" aria-label={t('Поделиться')} title={t('Поделиться')} disabled={!avail.length && !(kind === 'own' && account.signedIn && !offline.on)} onclick={share}>
      <Icon name="share" size={16} />
    </button>
    <button class="tool plain" class:on={sortIdx > 0} title={t('Сортировка: {sort}', { sort: t(sort.label) })} onclick={cycleSort}>
      <Icon name="sort" size={16} />{#if sortIdx > 0} {t(sort.label)}{/if}
    </button>
    <label class="find">
      <Icon name="search" size={15} />
      <input placeholder={t('Найти')} bind:value={filter} spellcheck="false" />
    </label>
  {/snippet}
</CollectionHeader>

<!-- прокручиваются только треки, шапка и кнопки стоят на месте; где ты в списке — показывает
     горизонтальная «палочка» под кнопками (вертикальной полосы справа нет) -->
<ScrollStick target={tracksEl} />
<div data-library-rows class="tracks" id="tracks" bind:this={tracksEl}>
  {#if kind === 'service' && offline.on && !items.length}
    <EmptyState icon="wifiOff" title={t('Недоступно в офлайне')} text={t('Плейлисты сервисов открываются только с сетью.')} />
  {:else if error}
    <EmptyState icon="key" title={t('Не получилось открыть')} text={error} />
  {:else if loading}
    <div class="skeleton">{#each { length: 8 } as _, i (i)}<div class="sk"></div>{/each}</div>
  {:else if kind === 'offline' && !items.length}
    <EmptyState icon="wifiOff" title={t('Офлайн: здесь ничего нет')} text={t('Треков отсюда на этом компьютере больше нет.')} />
  {:else if !items.length}
    <EmptyState
      icon={headIcon}
      title={t('Пока пусто')}
      text={kind === 'favorites'
        ? t('Нажми на сердце у трека — он появится здесь.')
        : kind === 'local'
          ? t('Добавь папку с музыкой в Настройках → Хранилище — mp3, flac, m4a, ogg, opus и wav появятся здесь.')
          : kind === 'downloads'
            ? t('Скачай трек из его меню — он появится здесь и будет играть без сети.')
            : t('Добавляй треки через меню трека: «Добавить в плейлист».')}
    />
  {:else if !avail.length}
    <EmptyState icon="wifiOff" title={t('Офлайн: здесь ничего нет')} text={t('Ни одного трека из «{title}» нет на этом компьютере.', { title: heading })} />
  {:else if !visible.length}
    <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('В «{title}» нет «{query}».', { title: heading, query: filter.trim() })} />
  {:else}
    <div class="list track-table">
      {#each shown as t, i (t.item_id ?? t.ref + i)}
        <div
          in:freshIn={{ fresh, key: rowKey(t, i) }}
          class="drag"
          class:over={dragOver === i && dragFrom !== t.item_id}
          draggable={canReorder && !selecting}
          onpointerdown={(e) => {
            if (selecting && picked.has(selKey(t))) selectionTools?.grab(e, selKey(t))
          }}
          role="listitem"
          ondragstart={(e) => {
            if (selecting || !canReorder || !t.item_id) return e.preventDefault()
            dragFrom = t.item_id
            e.dataTransfer?.setData('application/x-sonar-row', 'move')
          }}
          ondragover={(e) => {
            if (dragFrom === null) return
            e.preventDefault()
            dragOver = i
          }}
          ondragend={() => (dragFrom = dragOver = null)}
          ondrop={(e) => (e.preventDefault(), drop(selKey(t)))}
        >
          <TrackRow
            track={t}
            addedAt={t.added_at}
            playlistId={kind === 'own' ? id : undefined}
            itemId={kind === 'own' ? t.item_id : undefined}
            addedBy={adderOf(members, t.added_by)}
            {selecting}
            selected={picked.has(selKey(t))}
            onselect={(shift) => pickRow(selKey(t), shift)}
            canAct={kind === 'own' ? rowReady : undefined}
            onremove={kind === 'own' ? removeRow : undefined}
            onlockedremove={access && !access.allows(t.item_id) ? () => removeRow(t) : undefined}
            onplay={() => play(t)}
          />
        </div>
      {/each}
      {#if shown.length < visible.length}
        <div class="more" use:nearEnd={{ key: limit, onreach: () => (limit = growLimit(limit, visible.length)) }}></div>
      {/if}
    </div>
  {/if}
</div>

{#if repairing}<LibraryBatch repair tracks={repairable} excluded={broken.length-repairable.length} onclose={() => repairing=false}/>{/if}

<style>
  .find {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    width: 200px;
    height: 34px;
    padding: 0 var(--sp-3);
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text-3);
  }
  .find:focus-within {
    border-color: var(--border-strong);
  }
  .find input,
  .rename input {
    flex: 1;
    min-width: 0;
    background: none;
    border: 0;
    outline: none;
    user-select: text;
  }
  .rename {
    display: flex;
    gap: 6px;
  }
  .rename input {
    width: 200px;
    height: 34px;
    padding: 0 var(--sp-3);
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--border-strong);
  }
  :global(.tool.danger) {
    color: var(--danger) !important;
  }
  .tracks {
    flex: 1;
    min-height: 0;
    margin: var(--sp-1) 0 0;
    padding: 0 0 var(--sp-5);
    overflow-y: auto;
    scrollbar-width: none;
  }
  .tracks:has(> :global(.empty)) {
    container: list-state / size;
  }
  @container list-state (max-height: 300px) {
    .tracks > :global(.empty) {
      padding: var(--sp-3) var(--sp-4);
      gap: var(--sp-2);
      overflow-wrap: anywhere;
    }
    .tracks > :global(.empty p) {
      max-width: 56ch;
    }
    .tracks > :global(.empty .badge) {
      display: none;
    }
  }
  .tracks::-webkit-scrollbar {
    display: none;
  }
  .list {
    display: flex;
    flex-direction: column;
  }
  .drag {
    border-radius: var(--radius-m);
    border-top: 2px solid transparent;
    /* строки вне экрана не раскладываются и не рисуются */
    content-visibility: auto;
    contain-intrinsic-size: auto 56px;
  }
  /* сторож окна списка — невидимая строка в самом низу */
  .more {
    height: 1px;
  }
  .collab {
    padding: 1px var(--sp-2);
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 600;
  }
  .drag :global(.row.selected:not(.limited)) { cursor: grab; }
  .drag.over {
    border-top-color: var(--accent);
  }
  .skeleton {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
  }
  .sk {
    height: 56px;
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
</style>
