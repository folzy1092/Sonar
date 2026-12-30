<script lang="ts">
  import { focusLayer, ownsLayer } from '../lib/focus-layer'
  import { tick } from 'svelte'
  import { bindMenuLayout } from './track-menu-layout'
  import { playlistRows } from '../player/playlist-queue'
  // Меню плейлиста (правый клик по плитке в медиатеке): открыть, слушать, перемешать, следующими, в
  // очередь, скопировать название. У плейлиста сервиса ещё ⊕ «В мои плейлисты» и сайт сервиса, у своего
  // плейлиста Sonar — ⊕ «Сделать копию», «Переименовать», «Лайкнуть все треки» и внизу «Скрыть плейлист» / «Показать плейлист»
  // (решение владельца 2026-11-17). Любимые — те же действия и «Очистить Любимые» с двойным подтверждением
  // окном по центру (второй раз — «Да» через 3 с). Треки сервиса грузятся один раз и запоминаются.
  // «Экспорт ›» у всех трёх — подменю M3U8 / CSV / JSON (ExportItems, export.ts), файл — в окне «Сохранить как».
  // «Собрать сет» у всех трёх — шторка сет-билдера (player/blend/set-builder.svelte.ts, docs/PACK_2.md §1). «Свести в
  // сет» отсюда убран (владелец 2026-12-07: два почти одинаковых пункта) — быстрый сет остался в «Сведении» плеера.
  import ImportHistory from '../pages/ImportHistory.svelte'
  import { settings } from '../lib/settings.svelte'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import LogoMark from '../components/LogoMark.svelte'
  import type { IconName } from '../components/icons'
  import { playlistMenu, withOwn, withPlayableOwn, withFav, withPlayableFav } from '../lib/playlist-menu.svelte'
  import { api, errorText, type Playlist, type ServicePlaylist, type Track } from '../lib/api'
  import { library } from '../lib/library.svelte'
  import { toast } from '../lib/toast.svelte'
  import { tracksText } from '../lib/format'
  import { player } from '../player/player.svelte'
  import { roomLive, type RoomBatchTarget } from '../lib/rooms/room-live.svelte'
  import { canEditQueue } from '../lib/rooms/room-core'
  import { setBuilder } from '../player/blend/set-builder.svelte'
  import { router } from './router.svelte'
  import { pop, rise } from '../lib/motion'
  import { t } from '../lib/i18n.svelte'
  import { byId, isTrackRef, playlistWebUrl, serviceOf } from '../lib/services'
  import { confirm } from '../lib/confirm.svelte'
  import NavIcon from '../components/NavIcon.svelte'
  import ExportItems from './ExportItems.svelte'
  import type { ExportFormat } from '../lib/export'
  import { saveExport } from '../lib/export-save'
  import { downloads } from '../lib/downloads.svelte'
  import { pins } from '../lib/pins.svelte'
  import { saveCover } from '../lib/cover-save'
  import { offline } from '../lib/offline.svelte'
  import { account } from '../lib/account.svelte'
  import { friends } from '../lib/friends.svelte'
  import { invite, isOwner, leave } from '../lib/collab'
  import { listShareBody, listShareSource } from '../lib/list-share'
  import { shareList } from '../lib/list-share-action'
  import { importScopeEpoch } from '../lib/import-scope'
  import { importStamp, removeOwnedList, saveToMine } from '../lib/save-mine.svelte'

  let history = $state('')
  const W = 260
  let el: HTMLElement | undefined = $state()
  let pos = $state({ left: 0, top: 0 })
  const p = $derived(playlistMenu.target)
  const own = $derived(playlistMenu.own)
  const fav = $derived(playlistMenu.fav)
  const repairState = $derived(playlistMenu.pageActions?.repairState())
  /** Сервис плейлиста (lib/services); не распознан — Яндекс, как раньше. */
  const svc = $derived(byId(serviceOf(p?.ref)) ?? byId('ym')!)

  const cache = new Map<string, Promise<Track[]>>()
  let cacheEpoch = importScopeEpoch()
  let cacheStamp = ''
  function tracksOf(pl: ServicePlaylist, scopeToken: string): Promise<Track[]> {
    if (cacheEpoch !== importScopeEpoch() || cacheStamp !== scopeToken) {
      cacheStamp = scopeToken
      cache.clear()
      cacheEpoch = importScopeEpoch()
    }
    let list = cache.get(pl.ref)
    if (!list) {
      list = api.servicePlaylist(pl.ref, scopeToken).then((r) => r.tracks)
      list.catch(() => { if (cache.get(pl.ref) === list) cache.delete(pl.ref) })
      cache.set(pl.ref, list)
    }
    return list
  }

  /** Что показывает меню: действия или подменю «Экспорт». Новый плейлист — снова действия. */
  let view = $state<'main' | 'export' | 'rename'>('main')
  /** «Переименовать» своего плейлиста — поле прямо в меню (COMMUNITY Э10: копию переименовывают как любой свой). */
  let newName = $state('')

  async function renameOwn() {
    const pl = own
    const name = newName.trim()
    if (!pl || !name) return
    playlistMenu.close()
    if (name === pl.name) return
    try {
      await api.updatePlaylist(pl.id, { name })
      await library.refreshPlaylists()
    } catch (e) {
      toast.show(errorText(e))
    }
  }
  $effect(() => {
    p
    own
    fav
    view = 'main'
  })

  // не вылезать за окно
  $effect(() => {
    if ((!p && !own && !fav) || !el) return
    const page = playlistMenu.pageActions
    if (page) return bindMenuLayout(el, page.anchor, playlistMenu.x, playlistMenu.y, true, () => {
      if (playlistMenu.pageActions === page) playlistMenu.close()
    })
    view // подменю «Экспорт» короче — после смены пересчитать
    repairState // новый статус или число недоступных ссылок меняет высоту меню
    // Anchored and right-click opens can reuse the DOM while the previous outro is still in flight.
    el.style.visibility = ''
    el.style.maxHeight = ''
    el.style.width = `${W}px`
    const h = el.offsetHeight
    const left = Math.min(Math.max(8, playlistMenu.x), innerWidth - W - 8)
    const top = Math.min(playlistMenu.y, innerHeight - h - 8)
    pos = { left, top: Math.max(8, top) }
  })

  function onPointerDown(e: PointerEvent) {
    // Primary dismissal is atomic in focusLayer. Right-click may open another menu.
    if ((e.button !== 1 && e.button !== 2) || !el || !ownsLayer(el)) return
    if ((p || own || fav) && el && !el.contains(e.target as Node)) playlistMenu.close()
  }

  /** Действие с треками плейлиста: меню закрывается сразу, треки догружаются в фоне. */
  function withTracks(fn: (tracks: Track[], pl: ServicePlaylist, scopeToken: string) => unknown, done?: string) {
    const pl = p
    if (!pl) return
    playlistMenu.close()
    const epoch = importScopeEpoch()
    const scopeToken = importStamp()
    tracksOf(pl, scopeToken)
      .then((tracks) => {
        if (epoch !== importScopeEpoch() || scopeToken !== importStamp()) return
        if (!tracks.length) return toast.show(t('В плейлисте нет треков'))
        fn(tracks, pl, scopeToken)
        if (done) toast.show(done)
      })
      .catch((e) => { if (epoch === importScopeEpoch() && scopeToken === importStamp()) toast.show(errorText(e)) })
  }

  const queueLabel = $derived(roomLive.inActiveRoom && roomLive.room
    ? canEditQueue(roomLive.room, roomLive.me) ? t('В очередь комнаты') : t('Предложить в комнату')
    : t('В очередь'))

  function queuePlaylist(kind: 'fav' | 'own' | 'service') {
    // Capture before the async playlist lookup. A room switch cannot fall
    // through into a local player queue or send to a different room.
    const target: RoomBatchTarget | null = roomLive.inActiveRoom ? roomLive.batchTarget() : null
    if (target && (!target.valid() || !roomLive.batchProtocol)) {
      playlistMenu.close()
      return toast.show(!roomLive.batchProtocol ? t('Чтобы использовать это действие, нужно обновить Sonar.') : t('Очередь изменилась. Проверь её перед отправкой.'))
    }
    const add = async (rows: Track[]) => {
      if (target) return roomLive.submitPlaylistBatch(rows, target)
      if (roomLive.inActiveRoom) return toast.show(t('Очередь изменилась. Проверь её перед отправкой.'))
      await player.addToQueue(rows, false)
      toast.show(t('Треки добавлены в очередь'))
    }
    if (kind === 'fav') return withPlayableFav(add)
    if (kind === 'own') return withPlayableOwn((rows, pl) => add(playlistRows(rows, pl.id)))
    return withTracks(add)
  }

  /** Очистить Любимые — два вопроса подряд, во втором «Да» доступна через 3 секунды. */
  async function clearFav() {
    playlistMenu.close()
    const first = await confirm.ask({
      title: t('Очистить Любимые?'),
      text: t('Из Любимых уберутся все треки. Альбомы и исполнители останутся.'),
      yes: t('Да'),
      no: t('Нет'),
      danger: true,
    })
    if (!first) return
    const sure = await confirm.ask({
      title: t('Точно очистить Любимые?'),
      text: t('Это действие невозможно отменить.'),
      yes: t('Да, очистить'),
      no: t('Нет'),
      danger: true,
      delay: 3,
    })
    if (sure) await library.clearFavorites()
  }

  /** Приватность: этот плейлист не виден никому в профиле (Аккаунт → Приватность). */
  const privateIds = $derived(settings.get('privacy.hidden_playlists') ?? [])
  function togglePrivate() {
    const pl = own
    if (!pl) return
    playlistMenu.close()
    const was = privateIds.includes(pl.id)
    settings.set('privacy.hidden_playlists', was ? privateIds.filter((id) => id !== pl.id) : [...privateIds, pl.id])
    toast.show(was ? t('Плейлист снова виден в профиле') : t('Плейлист скрыт от других'))
  }

  async function toggleHidden() {
    const pl = own
    if (!pl) return
    playlistMenu.close()
    try {
      await api.updatePlaylist(pl.id, { hidden: !pl.hidden })
      toast.show(pl.hidden ? t('Плейлист снова виден') : t('Плейлист скрыт из «Все»'))
      await library.refreshPlaylists()
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  // удаление — в два клика: первый превращает пункт в красное «Точно удалить?», второй удаляет
  let confirmDelete = $state.raw<{ list: Playlist; stamp: string } | null>(null)
  /** Раскрыт список друзей «Пригласить друга». */
  let inviting = $state(false)

  function openInvite() {
    inviting = !inviting
    if (inviting) void friends.refresh()
  }

  async function inviteFriend(id: string, username: string) {
    playlistMenu.close()
    try {
      await invite(id, username)
      toast.show(t('@{name} теперь в плейлисте', { name: username }))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async function leaveOwn(id: string) {
    const me = account.user?.username
    if (!me) return
    playlistMenu.close()
    const ok = await confirm.ask({ title: t('Выйти из совместного плейлиста?'), text: t('Он пропадёт из твоей медиатеки, а твои треки в нём останутся у остальных.'), yes: t('Выйти'), no: t('Отмена') })
    if (!ok) return
    try {
      await leave(id, me)
      toast.show(t('Готово: тебя больше нет в этом плейлисте'))
    } catch (e) {
      toast.show(errorText(e))
    }
  }
  $effect(() => {
    own
    inviting = false
    confirmDelete = null
  })
  async function removeOwn() {
    const pl = own
    if (!pl) return
    if (!confirmDelete) {
      confirmDelete = { list: $state.snapshot(pl), stamp: importStamp() }
      return
    }
    const review = confirmDelete
    playlistMenu.close()
    if (await removeOwnedList(review.list, review.stamp) && router.page === 'playlist' && router.param === review.list.id) router.back()
  }

  async function copyOwnTitle() {
    const pl = own
    playlistMenu.close()
    if (!pl) return
    try {
      await navigator.clipboard.writeText(pl.name)
      toast.show(t('Название скопировано'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }

  async function copyTitle() {
    const pl = p
    playlistMenu.close()
    if (!pl) return
    try {
      await navigator.clipboard.writeText(pl.owner ? `${pl.title} — ${pl.owner}` : pl.title)
      toast.show(t('Название скопировано'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }

  /** «Поделиться» плейлистом сервиса — ссылка на него на сайте сервиса. У своего плейлиста Sonar ссылки нет:
   *  страницы плейлиста по ссылке пока нет, там пункт неактивен. */
  async function shareService(url: string) {
    playlistMenu.close()
    try {
      await navigator.clipboard.writeText(url)
      toast.show(t('Ссылка скопирована'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }

  /** Экспорт в файл: треки берутся так же, как для остальных действий (Любимые и свой — из базы). */
  function exportAs(format: ExportFormat) {
    if (fav) return withFav((list) => saveExport(format, t('Любимые'), list))
    if (own) return withOwn((list, pl) => saveExport(format, pl.name, list))
    withTracks((list, pl) => saveExport(format, pl.title, list))
  }

  let parentRow = -1
  function enter(next: 'rename' | 'export') {
    parentRow = [...(el?.querySelectorAll('[role=menuitem]') ?? [])].indexOf(document.activeElement!)
    view = next
    void tick().then(() => {
      if (el && ownsLayer(el)) el.querySelector<HTMLElement>('.back, .rename input')?.focus()
    })
  }

  function back() {
    if (view !== 'main') {
      view = 'main'
      void tick().then(() => {
        if (!el || !ownsLayer(el)) return
        const rows = el.querySelectorAll<HTMLElement>('[role=menuitem]')
        ;(rows[parentRow] ?? rows[0])?.focus()
      })
    } else if (confirmDelete) confirmDelete = null
    else if (inviting) inviting = false
    else playlistMenu.close()
  }

  function onKey(e: KeyboardEvent) {
    if (e.key === 'ArrowLeft' && view === 'export') {
      e.preventDefault()
      back()
    } else if (e.key === 'ArrowRight' && document.activeElement?.matches('[aria-haspopup=menu]')) {
      e.preventDefault()
      enter('export')
    }
  }

  /** Адрес на сайте сервиса: у Яндекса он собирается из ref, у SoundCloud без адреса — пункта нет. */
  const webUrl = $derived(p ? playlistWebUrl(p.ref) : null)
</script>

{#if history}<ImportHistory id={history} onclose={() => history = ''} />{/if}

<svelte:window onpointerdown={onPointerDown} onblur={() => playlistMenu.close()} />

{#snippet exportEntry()}
  <button class="item" role="menuitem" aria-haspopup="menu" onclick={() => enter('export')}>
    <Icon name="download" size={17} />
    <span>{t('Экспорт')}</span>
    <Icon name="chevronRight" size={15} />
  </button>
{/snippet}

<!-- «Закрепить в панели» / «Открепить» (PC_POLISH 2.2в) — у Любимых, своих плейлистов и плейлистов сервисов -->
{#snippet pinEntry(ref: string, toggle: () => void)}
  {@const on = pins.has(ref)}
  <button
    class="item"
    role="menuitem"
    onclick={() => playlistMenu.runAndClose(toggle)}
  >
    <Icon name="pin" size={17} filled={on} />
    <span>{on ? t('Открепить от панели') : t('Закрепить в панели')}</span>
  </button>
{/snippet}

{#snippet item(icon: IconName, label: string, fn: () => unknown)}
  <button class="item" role="menuitem" onclick={fn}>
    <Icon name={icon} size={17} />
    <span>{label}</span>
  </button>
{/snippet}

{#snippet repairEntry()}
  {#if repairState?.count}
    <button class="item repair" role="menuitem" disabled={!!repairState.disabledReason} onclick={() => {
      const action = playlistMenu.pageActions
      if (action) playlistMenu.runAndClose(action.repair)
    }}>
      <Icon name="link" size={17} />
      <span>{t('Недоступные ссылки: {n}',{n:repairState.count})}</span>
    </button>
    {#if repairState.disabledReason}<p class="hint">{repairState.disabledReason}</p>{/if}
  {/if}
{/snippet}

{#if fav}
  <div
    class="menu"
    role="menu"
    use:focusLayer={{kind:'menu', back, dismiss:() => playlistMenu.close(), keys:onKey, anchor:playlistMenu.pageActions?.anchor}}
    tabindex="-1"
    bind:this={el}
    style:left="{pos.left}px"
    style:top="{pos.top}px"
    style:width="{W}px"
    in:pop={{ y: -6 }}
    out:pop={{ y: -6 }}
    oncontextmenu={(e) => e.preventDefault()}
  >
    <div class="head">
      <span class="fav-art"><NavIcon name="heart" active size={24} /></span>
      <div class="meta">
        <b>{t('Любимые')}</b>
        <span>{t('Лайкнутые треки')}</span>
        {#if library.liked.size}<small>{tracksText([...library.liked].filter(isTrackRef).length)}</small>{/if}
      </div>
      <span class="svc" title="Sonar"><LogoMark size={20} spin={false} /></span>
    </div>

    {#if view === 'export'}
      <ExportItems onback={back} onpick={exportAs} />
    {:else}
      <!-- переход локальный: при открытии меню строки не «въезжают», только при возврате из «Экспорт» -->
      <div in:rise={{ y: 6, duration: 220 }}>
        {@render item('play', t('Слушать'), () => withPlayableFav((list) => player.playList(list, 0, 'favorites', t('Любимые'))))}
        {@render item('shuffle', t('Слушать вперемешку'), () => withPlayableFav((list) => player.playShuffled(list, 'favorites', t('Любимые'))))}
        {@render item('waveform', t('Собрать сет'), () => withPlayableFav((list) => setBuilder.start(list, t('Любимые'))))}
        <hr />
        {#if !roomLive.inActiveRoom}{@render item('playNext', t('Следующими'), () => withPlayableFav((list) => player.addToQueue(list, true), t('Треки будут играть следующими')))}{/if}
        {@render item('queue', queueLabel, () => queuePlaylist('fav'))}
        <hr />
        {@render repairEntry()}
        {@render item('stack', t('Найти дубли'), () => {
          playlistMenu.close()
          router.go('dupes', 'favorites')
        })}
        {@render item('share', t('Поделиться'), () => withFav((list) => shareList(listShareBody('playlist', t('Любимые'), list))))}
        {@render item('cloudDown', t('Скачать все Любимые'), () => withFav((list) => downloads.download(list)))}
        {@render pinEntry('liked', () => pins.toggle({ ref: 'liked', title: '', cover: null }))}
        {@render exportEntry()}
        <hr />
        <button class="item danger" role="menuitem" onclick={clearFav}>
          <Icon name="trash" size={17} />
          <span>{t('Очистить Любимые')}</span>
        </button>
      </div>
    {/if}
  </div>
{:else if own}
  {@const ctx = `playlist:${own.id}`}
  <div
    class="menu"
    role="menu"
    use:focusLayer={{kind:'menu', back, dismiss:() => playlistMenu.close(), keys:onKey, anchor:playlistMenu.pageActions?.anchor}}
    tabindex="-1"
    bind:this={el}
    style:left="{pos.left}px"
    style:top="{pos.top}px"
    style:width="{W}px"
    in:pop={{ y: -6 }}
    out:pop={{ y: -6 }}
    oncontextmenu={(e) => e.preventDefault()}
  >
    <div class="head">
      <Cover url={own.covers[0]} size={52} />
      <div class="meta">
        <b>{own.name}</b>
        <span>{own.hidden ? t('Скрыт') : t('Свой плейлист')}</span>
        {#if own.track_count}<small>{tracksText(own.track_count)}</small>{/if}
      </div>
      <span class="svc" title="Sonar"><LogoMark size={20} spin={false} /></span>
    </div>

    {#if view === 'export'}
      <ExportItems onback={back} onpick={exportAs} />
    {:else if view === 'rename'}
      <form class="rename" in:rise={{ y: 6, duration: 220 }} onsubmit={(e) => (e.preventDefault(), renameOwn())}>
        <!-- svelte-ignore a11y_autofocus -->
        <input bind:value={newName} maxlength="200" spellcheck="false" autofocus aria-label={t('Название плейлиста')} />
        <button class="item" type="submit" disabled={!newName.trim()}><Icon name="check" size={17} /><span>{t('Сохранить')}</span></button>
      </form>
    {:else}
      <div in:rise={{ y: 6, duration: 220 }}>
        {@render item('play', t('Слушать'), () => withPlayableOwn((list, pl) => player.playList(list, 0, ctx, pl.name)))}
        {@render item('shuffle', t('Слушать вперемешку'), () => withPlayableOwn((list, pl) => player.playShuffled(list, ctx, pl.name)))}
        {@render item('waveform', t('Собрать сет'), () => withPlayableOwn((list, pl) => setBuilder.start(list, pl.name, pl.id)))}
        <hr />
        {#if !roomLive.inActiveRoom}{@render item('playNext', t('Следующими'), () => withPlayableOwn((list, pl) => player.addToQueue(playlistRows(list, pl.id), true), t('Треки будут играть следующими')))}{/if}
        {@render item('queue', queueLabel, () => queuePlaylist('own'))}
        <hr />
        {@render repairEntry()}
        {@render item('heart', t('Лайкнуть все треки'), () =>
          withOwn(async (list) => {
            const n = await library.likeAll(list)
            if (n === null) return
            return n ? t('Добавлено в Любимые: {tracks}', { tracks: tracksText(n) }) : t('Все треки уже в Любимых')
          }),
        )}
        <!-- ⊕ — одна кнопка «в свои» везде (COMMUNITY Э10); у своего это новая копия «(копия)» -->
        {@render item('addCircle', t('Сделать копию'), () => withOwn((list, pl) => saveToMine({ name: pl.name, tracks: list })))}
        {#if isOwner(own, account.user?.username)}
          {@render item('pencil', t('Переименовать'), () => ((newName = own.name), enter('rename')))}
        {/if}
        {@render item('copy', t('Копировать название'), copyOwnTitle)}
        {@render item('share', t('Поделиться'), () => withOwn((list, pl) => shareList(listShareBody('playlist', pl.name, list, { playlistId: pl.id }), listShareSource(pl.id) ?? undefined), undefined, true))}
        {#if own.source_ref && !own.owner && !own.collaborators.length}
          {@render item('history', t('История импорта'), () => playlistMenu.runAndClose(() => history = own.id))}
        {/if}
        {@render item('stack', t('Найти дубли'), () => playlistMenu.runAndClose(() => router.go('dupes', own.id)))}
        <!-- совместный плейлист (docs/API.md «Совместные плейлисты»): владелец зовёт друзей, участник может выйти -->
        {#if isOwner(own, account.user?.username)}
          <button class="item" role="menuitem" disabled={!account.signedIn || offline.on} onclick={openInvite}>
            <Icon name="user" size={17} />
            <span>{t('Пригласить друга')}</span>
          </button>
          {#if inviting}
            <div class="invite" role="group" aria-label={t('Пригласить друга')}>
              {#each (friends.list ?? []).filter((f) => !own.collaborators.some((c) => c.username === f.username)) as f (f.username)}
                <button class="item sub" role="menuitem" onclick={() => inviteFriend(own.id, f.username)}>
                  <span>{f.display_name || f.username}</span><small>@{f.username}</small>
                </button>
              {:else}
                {#if friends.list === null && friends.trouble === 'error'}
                  <p class="hint" role="status">{t('Не удалось загрузить друзей')}</p>
                  <button class="item sub" role="menuitem" onclick={() => friends.refresh()}>{t('Повторить')}</button>
                {:else}
                  <p class="hint">{friends.list === null ? t('Загружаю…') : t('Некого звать: добавь друзей в «Друзьях»')}</p>
                {/if}
              {/each}
            </div>
          {/if}
        {:else}
          {@render item('x', t('Выйти из совместного плейлиста'), () => leaveOwn(own.id))}
        {/if}
        {@render item('cloudDown', t('Скачать плейлист'), () => withPlayableOwn((list) => downloads.download(list)))}
        {@render pinEntry(own.id, () => pins.toggleOwn(own))}
        {#if own.covers[0]?.startsWith('https://') && !offline.on}
          {@const cover = own.covers[0]}
          {@render item('photo', t('Скачать обложку'), () => playlistMenu.runAndClose(() => void saveCover(cover, own.name)))}
        {/if}
        {@render exportEntry()}
        <!-- участник совместного: скрыть и удалить может только владелец (сервер откатит), у него — «Выйти» выше -->
        {#if isOwner(own, account.user?.username)}
          <hr />
          {@render item(own.hidden ? 'eye' : 'eyeOff', own.hidden ? t('Показать плейлист') : t('Скрыть плейлист'), toggleHidden)}
          {@render item(privateIds.includes(own.id) ? 'eye' : 'lock', privateIds.includes(own.id) ? t('Показать другим') : t('Скрыть от других'), togglePrivate)}
          <button class="item danger" class:sure={confirmDelete} role="menuitem" onclick={removeOwn}>
            <Icon name="trash" size={17} />
            <span>{confirmDelete ? t('Точно удалить?') : t('Удалить плейлист')}</span>
          </button>
        {/if}
      </div>
    {/if}
  </div>
{:else if p}
  {@const ctx = `playlist:${p.ref}`}
  <div
    class="menu"
    role="menu"
    use:focusLayer={{kind:'menu', back, dismiss:() => playlistMenu.close(), keys:onKey}}
    tabindex="-1"
    bind:this={el}
    style:left="{pos.left}px"
    style:top="{pos.top}px"
    style:width="{W}px"
    in:pop={{ y: -6 }}
    out:pop={{ y: -6 }}
    oncontextmenu={(e) => e.preventDefault()}
  >
    <div class="head">
      <Cover url={p.cover_url} size={52} />
      <div class="meta">
        <b>{p.title}</b>
        <span>{p.owner || t(svc.name)}</span>
        {#if p.track_count}<small>{tracksText(p.track_count)}</small>{/if}
      </div>
      <span class="svc"><SourceIcon service={svc.id} size={20} plain /></span>
    </div>

    {#if view === 'export'}
      <ExportItems onback={back} onpick={exportAs} />
    {:else}
      <div in:rise={{ y: 6, duration: 220 }}>
        {@render item('play', t('Слушать'), () => withTracks((list, pl) => player.playList(list, 0, ctx, pl.title)))}
        {@render item('shuffle', t('Слушать вперемешку'), () => withTracks((list, pl) => player.playShuffled(list, ctx, pl.title)))}
        {@render item('waveform', t('Собрать сет'), () => withTracks((list, pl) => setBuilder.start(list, pl.title)))}
        <hr />
        {#if !roomLive.inActiveRoom}{@render item('playNext', t('Следующими'), () => withTracks((list) => player.addToQueue(list, true), t('Треки будут играть следующими')))}{/if}
        {@render item('queue', queueLabel, () => queuePlaylist('service'))}
        <hr />
        {@render item('addCircle', t('В мои плейлисты'), () => withTracks((list, pl, scopeToken) => saveToMine({ name: pl.title, tracks: list, source: pl.ref, scopeToken })))}
        {@render item('copy', t('Копировать название'), copyTitle)}
        {#if webUrl}
          {@const shareUrl = webUrl}
          {@render item('share', t('Поделиться'), () => shareService(shareUrl))}
        {/if}
        {@render item('cloudDown', t('Скачать плейлист'), () => withTracks((list) => downloads.download(list)))}
        {#if pins.canPin(p.ref)}
          {@render pinEntry(p.ref, () => pins.toggle({ ref: p.ref, title: p.title, cover: p.cover_url }))}
        {/if}
        {#if p.cover_url?.startsWith('https://') && !offline.on}
          {@const cover = p.cover_url}
          {@render item('photo', t('Скачать обложку'), () => playlistMenu.runAndClose(() => void saveCover(cover, p.title)))}
        {/if}
        {@render exportEntry()}
        {#if webUrl}
          {@const url = webUrl}
          {@render item('link', t(svc.openIn ?? 'Открыть в Яндекс Музыке'), () => {
            playlistMenu.close()
            void api.openUrl(url).catch(() => {})
          })}
        {/if}
      </div>
    {/if}
  </div>
{/if}


<style>
  .menu {
    max-height: calc(100vh - 16px);
    overflow-y: auto;
    overscroll-behavior: contain;
    position: fixed;
    z-index: 58; /* выше всплывашки обновления (55), ниже тостов (60) */
    padding: 6px;
    border-radius: var(--radius-l);
    background: rgba(18, 18, 21, 0.96);
    border: 1px solid var(--border-strong);
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.55);
    backdrop-filter: blur(var(--menu-blur, 16px));
    transform-origin: top left;
  }
  .head {
    display: flex;
    gap: 10px;
    align-items: center;
    padding: 8px 8px 12px;
  }
  .meta {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .meta > b,
  .meta > span {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .svc {
    display: grid;
    flex: none;
    align-self: flex-start;
    margin-left: auto;
    padding-left: 4px;
  }
  .meta > span,
  small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .fav-art {
    display: grid;
    place-items: center;
    width: 52px;
    height: 52px;
    border-radius: var(--radius-s);
    background: var(--hover);
    flex: none;
  }
  hr {
    margin: 4px 8px;
    border: 0;
    border-top: 1px solid var(--border);
  }
  .item {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    height: 36px;
    padding: 0 10px;
    border-radius: var(--radius-s);
    color: var(--text-2);
    text-align: left;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .item span {
    flex: 1;
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .item.repair { min-height: 36px; height: auto; padding-block: 8px; }
  .item.repair span { white-space: normal; overflow-wrap: anywhere; }
  .item:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .item:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .item.danger:hover,
  .item.danger.sure {
    color: var(--danger, #ff5b5b);
  }
  .item.danger.sure {
    background: color-mix(in oklch, var(--danger, #ff5b5b) 14%, transparent);
  }
  .invite {
    display: grid;
    max-height: 180px;
    overflow-y: auto;
    padding-left: var(--sp-5, 24px);
  }
  .item.sub small {
    margin-left: auto;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .hint {
    margin: var(--sp-1) var(--sp-3);
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .rename {
    display: grid;
    gap: var(--sp-1);
    padding: var(--sp-1);
  }
  .rename input {
    height: var(--ctl-m);
    padding: 0 var(--sp-3);
    border-radius: var(--sp-2);
    border: 1px solid var(--border-strong);
    background: var(--plate);
    color: var(--text);
    font: inherit;
  }
  .rename input:focus {
    outline: none;
    border-color: var(--accent);
  }
</style>
