<script lang="ts">
  import { focusLayer, ownsLayer } from '../lib/focus-layer'
  import { playlistRow } from '../player/playlist-queue'
  // Меню трека по pc/Screenshot_29. Открывается и закрывается только кликом (правило владельца):
  // клик мимо, Esc или выбор пункта. «Добавить в плейлист ›» — тоже по клику, список внутри меню.
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import { ICONS } from '../lib/service-icons'
  import type { IconName } from '../components/icons'
  import { trackMenu } from '../lib/menu.svelte'
  import { library } from '../lib/library.svelte'
  import { toast } from '../lib/toast.svelte'
  import { player } from '../player/player.svelte'
  import { openRef, router } from './router.svelte'
  import { lyrics } from '../lyrics/lyrics.svelte'
  import { can, canEditQueue } from '../lib/rooms/room-core'
  import { roomLive, shareableTrack } from '../lib/rooms/room-live.svelte'
  import { windowsRoomText } from '../lib/rooms/windows-copy'
  import { search } from './search.svelte'
  import { byId, serviceOf } from '../lib/services'
  import { isMissingLocal, servicesQuery } from '../lib/local'
  import { tick, untrack } from 'svelte'
  import { fly } from '../lib/motion'
  import { bindMenuLayout } from './track-menu-layout'
  import { wave } from '../player/my-wave.svelte'
  import { fixedTempoWave } from '../player/blend/fixed-tempo-wave.svelte'
  import { waveWhyText } from '../lib/wave-why'
  import { t, lang } from '../lib/i18n.svelte'
  import { downloads } from '../lib/downloads.svelte'
  import { isLocalRef } from '../lib/services'
  import ArtistTasteSeg from '../components/ArtistTasteSeg.svelte'
  import { mainArtist } from '../lib/artist-prefs-core'
  import { api, errorText, type Track } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import { account } from '../lib/account.svelte'
  import { canShare, enrichShare, quickShareLink } from '../lib/share'
  import { isChosen, sourceChoices, sourceName, sourceValue, type SourceChoice } from '../lib/track-source'
  import type { TrackSources } from '../lib/api'
  import { saveArtistAvatar, saveCover, trackCoverName } from '../lib/cover-save'
  import { friends } from '../lib/friends.svelte'
  import { inbox } from '../lib/inbox.svelte'
  import { clientId, dmLive } from '../lib/dm/dm-live.svelte'
  import { MOOD_KEYS, moodLabel, normalizeMoods, toggleMood, type MoodKey } from '../lib/track-moods'

  import LocalVideoControls from '../components/LocalVideoControls.svelte'
  import YouTubeLink from '../components/YouTubeLink.svelte'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'

  type View = 'main' | 'downloads' | 'playlists' | 'share' | 'source' | 'suggest' | 'send' | 'mood' | 'localVideo' | 'youtube'
  let el = $state<HTMLElement>()
  let scroller = $state<HTMLElement>()
  let view = $state<View>('main')
  let direction = $state(1)
  let loadingFriends = $state(false)
  let friendRequest = 0
  let acted = false
  let opener: HTMLElement | null = null
  let stack: {view: View; scroll: number; row: View}[] = []
  /** Свои теги настроения (null — ещё читаем) и для какого трека. */
  let moods = $state<MoodKey[] | null>(null)
  let moodsFor = $state<string | null>(null)
  /** Теги не прочитались: `moods` остаётся null, чтобы клик не затёр настоящие теги одним новым. */
  let moodsFailed = $state(false)
  let moodsReq = 0
  /** «Играть из»: где трек есть (null — ещё ищем) и для какого трека. */
  let sources = $state<TrackSources | null>(null)
  let sourcesFor = $state<string | null>(null)
  let sourcesFailed = $state(false)
  let sourcesReq = 0
  let newName = $state('')

  const LOCALES = { ru: 'ru-RU', en: 'en-GB', uk: 'uk-UA', es: 'es-ES', de: 'de-DE', pl: 'pl-PL' } as const
  const target = $derived(trackMenu.target)
  const activeRoom = $derived.by(() => {
    const room = roomLive.room
    return room && !room.closed && roomLive.usable && can(room, roomLive.me, 'suggest') ? room : null
  })
  function openRoom() {
    if (lyrics.fullscreen) lyrics.close()
    router.go('social', 'room')
  }

  const liked = $derived(target ? library.isLiked(target.track.ref) : false)
  const showVideo = $derived(!!target?.playerVideo && target.track.ref === player.current?.ref)
  $effect(() => {
    if (target?.playerVideo && !showVideo) untrack(() => trackMenu.close())
    else if (view === 'localVideo' && remoteFlags.off('clips')) untrack(back)
  })

  const added = $derived(
    target?.addedAt ? new Date(target.addedAt).toLocaleDateString(LOCALES[lang()], { day: 'numeric', month: 'long', year: 'numeric' }) : null,
  )
  /** «Волна по треку» — только у сервисов с похожими (у файла с компьютера похожих нет). */
  const canWave = $derived(target ? !!byId(serviceOf(target.track.ref))?.caps.similar : false)
  /** «Почему этот трек» — у треков Sonar Mix: откуда он пришёл (не зависит от тумблера строки в плеере). */
  const why = $derived(target ? waveWhyText(target.track.why) : '')
  /** Сервис трека — знак в шапке (у файла с компьютера знака нет). */
  const svc = $derived(target ? serviceOf(target.track.ref) : null)
  /** Главный артист — для «Чаще · Реже · Никогда». */
  const main = $derived(target ? mainArtist(target.track) : { key: '', name: '' })
  const playlists = $derived(library.playlists.filter((p) => p.id !== target?.playlistId))
  /** «Играть из» — у треков сервисов (не файлов с компьютера) и не в офлайне: там ничего не найти. */
  const canPickSource = $derived(!!target && !isLocalRef(target.track.ref) && !offline.on)
  const choices = $derived(target && sourcesFor === target.track.ref ? sourceChoices(target.track.ref, sources) : [])
  /** Скачивание (`docs/OFFLINE.md` §8): файлу с компьютера не нужно — он и так на диске. */
  let storage = $state<Awaited<ReturnType<typeof api.trackAudioStorage>>>()
  $effect(() => {
    storage = undefined
    const opened = target
    const state = dl
    if (!opened || state === undefined || state === 'active' || state === 'queued') return
    const ref = opened.track.ref
    let alive = true
    void api.trackAudioStorage(ref).then(kind => {
      if (!alive || target !== opened || dl !== state || !kind) return
      storage = kind
      downloads.reconcileFile(ref, kind === 'downloaded')
    }).catch(() => { /* При ошибке IPC статус неизвестен. */ })
    return () => { alive = false }
  })
  const dl = $derived(target && !isLocalRef(target.track.ref) ? downloads.stateOf(target.track.ref) : undefined)

  const canTrackFile = $derived(dl === 'done' || dl === 'active' || dl === 'queued' || (dl !== undefined && dl !== 'unsupported' && !offline.on))
  const canCover = $derived(!offline.on && !!target?.track.cover_url?.startsWith('https://'))
  const artists = $derived(!target || offline.on ? [] : target.track.artists.filter((a, i, all) => a.ref && all.findIndex(b => b.ref === a.ref) === i))
  const canDownload = $derived(canTrackFile || canCover || artists.length > 0)

  function focusFirst() {
    if (!el || !ownsLayer(el)) return
    el?.querySelector<HTMLElement>('.back, .scroll button:not(:disabled), .scroll input:not([hidden])')?.focus({ preventScroll: true })
  }

  $effect.pre(() => {
    const current = target
    if (!current) return
    untrack(() => {
      opener = trackMenu.anchor ?? (document.activeElement instanceof HTMLElement ? document.activeElement : null)
      stack = []
      acted = false
      friendRequest++
      loadingFriends = false
      direction = 1
      view = trackMenu.startView
      newName = ''
      if (view === 'playlists') stack.push({view:'main',scroll:0,row:'playlists'})
      void library.load()
      void tick().then(() => { if (trackMenu.target === current) focusFirst() })
    })
  })

  $effect(() => {
    const current = target
    if (!current || !el) return
    return bindMenuLayout(el, trackMenu.anchor, trackMenu.x, trackMenu.y, trackMenu.useAnchorRect, () => { if (current === trackMenu.target) trackMenu.close() })
  })

  function enter(next: View) {
    if (next === view) return
    stack.push({view, scroll:scroller?.scrollTop ?? 0, row:next})
    view = next
    direction = 1
    void tick().then(() => {
      if (view !== next || !target) return
      if (scroller) scroller.scrollTop = 0
      focusFirst()
    })
  }

  $effect(() => {
    if (target && view === 'downloads' && !canDownload) untrack(back)
  })

  function closeToOpener() {
    trackMenu.close()
    if (opener?.isConnected) opener.focus({preventScroll:true})
  }

  function back() {
    const last = stack.pop()
    if (!last) { closeToOpener(); return }
    view = last.view
    direction = -1
    void tick().then(() => {
      if (!target || view !== last.view) return
      if (scroller) scroller.scrollTop = last.scroll
      const row = el?.querySelector<HTMLElement>(`[data-open="${last.row}"]`)
      if (row) row.focus({preventScroll:true}); else focusFirst()
    })
  }

  async function loadFriends() {
    const token = ++friendRequest
    loadingFriends = true
    // The retry button disappears during loading; keep keyboard navigation in the menu.
    if (el?.querySelector('.scroll')?.contains(document.activeElement)) focusFirst()
    try { await friends.refresh() } finally { if (token === friendRequest) loadingFriends = false }
  }

  function enterFriends(next: 'suggest' | 'send') {
    enter(next)
    if (friends.list === null || friends.trouble) void loadFriends()
  }

  function onPointerDown(e: PointerEvent) {
    if (e.button > 2 || !el || !ownsLayer(el)) return
    // нажатие по той же ⋮ не закрываем здесь — её клик сам закроет меню (иначе оно закрылось бы и открылось снова)
    if (trackMenu.useAnchorRect && trackMenu.anchor?.contains(e.target as Node)) return
    if (target && el && !el.contains(e.target as Node)) trackMenu.close()
  }

  function onKey(e: KeyboardEvent) {
    if (!target || !el) return
    if (e.key === 'ArrowLeft' && view !== 'main' && !(e.target instanceof HTMLInputElement)) {
      e.preventDefault(); e.stopImmediatePropagation()
      back()
      return
    }
    if (!el.contains(document.activeElement)) return
    if (e.key === 'ArrowRight' && document.activeElement instanceof HTMLElement && document.activeElement.dataset.open) {
      e.preventDefault(); e.stopImmediatePropagation(); document.activeElement.click(); return
    }
  }

  $effect(() => {
    if (target?.canAct && !target.canAct()) untrack(closeToOpener)
  })

  function run(fn: () => unknown) {
    if (acted || !target) return
    if (target.canAct && !target.canAct()) return closeToOpener()
    acted = true
    // Restore before the action: a confirmation dialog or route may take focus itself.
    if (opener?.isConnected) opener.focus({preventScroll:true})
    fn()
    trackMenu.close()
  }

  const TEMPO_SEARCH_TOAST_MS = 120_000

  async function startFixedTempo(track: Track) {
    // Held until the answer: analysis and candidate search take much longer than a default toast lives.
    const searching = t('Ищу треки в этом темпе…')
    toast.show(searching, TEMPO_SEARCH_TOAST_MS)
    const status = await fixedTempoWave.start(track, t('В темпе трека'))
    if (status === 'offline') toast.show(t('Нет сети для подбора по темпу'))
    else if (status === 'unavailable') toast.show(t('Этот трек недоступен'))
    else if (status === 'no-grid') toast.show(t('Не удалось определить ритм трека'))
    else if (status === 'no-matches') toast.show(t('Нет треков, которые подходят по темпу'))
    else if (status === 'unsafe') toast.show(t('Сейчас режим не включился. Попробуй ещё раз.'))
    else if (status === 'changed') toast.show(t('Подбор по темпу отменён: сменился трек'))
    else if (status === 'network') toast.show(t('Не удалось загрузить подборку. Проверь подключение к сети'))
    else if (status === 'failed') toast.show(t('Не удалось запустить подбор по темпу'))
    else if (status === 'active') toast.show(fixedTempoWave.bpm == null ? t('Подбор по звучанию') :
      t('От {bpm} BPM', {bpm: Math.round(fixedTempoWave.bpm)}))
    // 'idle': cancelled by the user or replaced by a newer run, which has its own toast. Drop only our own "searching".
    else if (fixedTempoWave.status !== 'loading' && toast.text === searching) toast.hide()
  }

  /** «Отправить другу»: личный тред (есть — тот же) и сообщение с карточкой трека (docs/DM.md);
   *  открытый чат с другим другом не переключается. */
  async function sendToFriend(username: string, name: string, track: Track) {
    try {
      const thread = await dmLive.open(username, { focus: false })
      const sent = await dmLive.send({
        id: clientId(),
        thread_id: thread,
        from: dmLive.me,
        text: '',
        attachments: [{ kind: 'track', ref: track.ref, title: track.title, artist: track.artist, cover_url: track.cover_url }],
        reply_to: null,
        sent_at: Date.now(),
        edited_at: null,
        deleted: false,
      })
      if (sent) toast.show(t('Отправлено: {name}', { name }))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  /** «Поделиться» — ссылка на страницу трека на сайте: в буфер быстро (код и двойники — в одном бюджете 1,5 с, иначе
   *  длинная с тем, что успело, — и тост это говорит), остальные двойники докладываются в фоне уже после копирования. */
  async function shareTrack(track: Track) {
    toast.show(t('Готовим ссылку…'), 1600)
    const userId = account.user?.id ?? null
    const who = { userId, currentUserId: () => account.user?.id ?? null }
    const getCode = offline.on || !account.signedIn ? null : (body: Record<string, unknown>) => account.shareCode(body)
    const getTwins = offline.on ? null : (tr: Track) => api.shareTwins(tr.ref, tr)
    const r = await quickShareLink(track, lang(), getCode, who, getTwins)
    if (!r) return
    const copied = await copy(r.url, r.short ? t('Ссылка на трек скопирована') : t('Короткую ссылку получить не удалось — скопирована длинная'))
    if (copied && getCode && getTwins) void enrichShare(track, getTwins, getCode, who)
  }

  /** Кладёт текст в буфер; успех в тосте — только если буфер сработал. */
  async function copy(text: string, done: string): Promise<boolean> {
    try {
      await navigator.clipboard.writeText(text)
      toast.show(done)
      return true
    } catch {
      toast.show(t('Не получилось скопировать'))
      return false
    }
  }

  /** «Играть из ›»: варианты ищутся при открытии подменю (двойники в других сервисах — как у резерва). */
  async function openSources(track: Track) {
    enter('source')
    if (sourcesFor === track.ref && sources) return
    sources = null
    sourcesFailed = false
    sourcesFor = track.ref
    const req = ++sourcesReq
    try {
      const found = await api.trackSources(track.ref, track)
      if (req === sourcesReq) sources = found
    } catch {
      if (req === sourcesReq) sourcesFailed = true
    }
  }

  /** «Настроение ›»: теги читаются при открытии подменю, клик ставит или снимает тег, меню остаётся открытым. */
  async function openMoods(track: Track) {
    enter('mood')
    if (moodsFor === track.ref && moods) return
    moods = null
    moodsFailed = false
    moodsFor = track.ref
    const req = ++moodsReq
    try {
      const found = await api.trackMoods(track.ref)
      if (req === moodsReq) moods = normalizeMoods(found)
    } catch {
      if (req === moodsReq) moodsFailed = true
    }
  }

  async function flipMood(track: Track, key: MoodKey) {
    if (moodsFor !== track.ref || !moods) return
    const before = moods
    moods = toggleMood(before, key)
    try {
      const saved = await api.setTrackMoods(track.ref, moods)
      if (moodsFor === track.ref) moods = normalizeMoods(saved)
    } catch {
      if (moodsFor === track.ref) moods = before
      toast.show(t('Не получилось сохранить выбор'))
    }
  }

  async function pickSource(track: Track, choice: SourceChoice) {
    trackMenu.close()
    if (sources && isChosen(choice, sources.pinned)) return
    try {
      await api.setTrackSource(track.ref, sourceValue(choice))
      if (sources) sources = { ...sources, pinned: sourceValue(choice) }
      toast.show(choice === 'auto' ? t('Трек снова играет как решит Sonar') : t('Играть из: {service}', { service: sourceName(choice) }))
      await player.sourceChanged(track.ref)
    } catch {
      toast.show(t('Не получилось сохранить выбор'))
    }
  }

  async function createWithTrack() {
    if (!target || !newName.trim()) return
    if (target.canAct && !target.canAct()) return closeToOpener()
    const tracks = [target.track]
    trackMenu.close()
    await library.createPlaylist(newName.trim(), tracks)
  }
  import TrackBookmarks from '../player/TrackBookmarks.svelte'
  let bookmarks = $state(false)
  $effect(() => { if (bookmarks && !player.bookmarkSource) bookmarks = false })
  import SignalDetails from '../player/SignalDetails.svelte'
  let audioDetails = $state(false)
</script>

{#if bookmarks && player.bookmarkSource}
  <TrackBookmarks onclose={() => bookmarks = false} />
{/if}
{#if audioDetails}
  <SignalDetails onclose={() => audioDetails = false} />
{/if}

<svelte:window onpointerdown={onPointerDown} onblur={() => { if (view !== 'localVideo') trackMenu.close() }} />

{#snippet item(icon: IconName, label: string, fn: () => unknown, filled = false)}
  <button class="item" class:selected={filled} role="menuitem" title={label} onclick={() => run(fn)}>
    <Icon name={icon} size={17} {filled} />
    <span>{label}</span>
  </button>
{/snippet}

{#snippet sub(to: View, icon: IconName, label: string, open: () => void)}
  <button class="item" role="menuitem" aria-haspopup="menu" data-open={to} title={label} onclick={open}>
    <Icon name={icon} size={17} /><span>{label}</span><Icon name="chevronRight" size={15} />
  </button>
{/snippet}

{#each target ? [target] : [] as opened (opened)}
  <div
    class="menu"
    role="menu"
    use:focusLayer={{kind:'menu', back:() => view !== 'main' ? back() : closeToOpener(), keys:onKey}}
    tabindex="-1"
    bind:this={el}
    aria-label={t('Меню трека')}
    oncontextmenu={(e) => e.preventDefault()}
  >
    <div class="head">
      <Cover url={opened.track.cover_url} size={40} />
      <div class="meta">
        <b title={opened.track.title}>{opened.track.title}</b>
        <span title={opened.track.artist}>{opened.track.artist}</span>
        {#if storage}
          <small>{storage === 'downloaded' ? t('Скачано') : storage === 'temporary' ? t('Временный кэш')
            : storage === 'prepared' ? t('Подготовлено для сведения') : t('Только онлайн')}</small>
        {/if}
        {#if added}<small>{t('Добавлен')} <b>{added}</b></small>{/if}
      </div>
      {#if svc && ICONS[svc]}<span class="svc"><SourceIcon service={svc} size={20} plain /></span>{/if}
    </div>
    {#if view !== 'main'}
      <button class="item back" role="menuitem" onclick={back} aria-label={t('Назад')}>
        <Icon name="chevronLeft" size={17} />
        <span>{view === 'downloads' ? t('Скачать') : view === 'share' ? t('Поделиться') :
          view === 'localVideo' ? t('Локальный видеофон') : view === 'youtube' ? windowsClipText('Ссылка на YouTube') : view === 'source' ? t('Играть из') : view === 'mood' ? t('Настроение трека') :
          view === 'suggest' ? t('Предложить другу') : view === 'send' ? t('Отправить другу') : t('Добавить в плейлист')}</span>
      </button>
    {/if}
    <div class="scroll" bind:this={scroller}>
      {#key view}
      <div class="contents" in:fly={{ x: direction * 7, duration: 160 }}>
    {#if why && view === 'main'}
      <div class="why" role="note" aria-label={t('Почему этот трек')}>
        <Icon name="info" size={15} />
        <span><small>{t('Почему этот трек')}</small>{why}</span>
      </div>
    {/if}

    {#if view === 'main'}
      {#if opened.queueAt !== undefined && player.partyEntryHeld(opened.queueAt, opened.queueId)}
        <div class="item off held" role="menuitem" aria-disabled="true">
          <Icon name="waveform" size={17} />
          <span>{t('Трек уже участвует в переходе.')}</span>
        </div>
      {:else}
        {@render item('playNext', t('Следующим'), () => player.playNextFromMenu(playlistRow(opened.track, opened.playlistId), opened.queueAt === undefined ? undefined : opened.queueId))}
        {#if player.canPlan('album', opened.queueAt === undefined ? undefined : opened.queueId)}
          {@render item('playNext', t('После этого альбома'), () => player.playNextFromMenu(playlistRow(opened.track, opened.playlistId), opened.queueAt === undefined ? undefined : opened.queueId, 'album'))}
        {/if}
        {#if player.canPlan('manual', opened.queueAt === undefined ? undefined : opened.queueId)}
          {@render item('queue', t('После ручных'), () => player.playNextFromMenu(playlistRow(opened.track, opened.playlistId), opened.queueAt === undefined ? undefined : opened.queueId, 'manual'))}
        {/if}
        {#if opened.queueAt !== undefined}
          {@const at = opened.queueAt}
          {@const id = opened.queueId}
          {@render item('trash', t('Убрать из очереди'), () => player.removeUpcoming(at, id))}
        {:else}
          {@render item('queue', t('В очередь'), () => player.addToQueue([playlistRow(opened.track, opened.playlistId)], false))}
        {/if}
      {/if}
      {#if activeRoom && shareableTrack(opened.track)}
        {@const edit = canEditQueue(activeRoom, roomLive.me)}
        {@render item('headphones', windowsRoomText(edit ? 'В очередь комнаты' : 'Предложить в комнату'),
          () => roomLive.op({ type: edit ? 'queue.add' : 'suggest', ref: opened.track.ref }))}
        {@render item('group', windowsRoomText('Открыть комнату'), openRoom)}
      {/if}
      {#if canWave}
        {@render item('bolt', t('Sonar Mix по треку'), () => wave.start(opened.track))}
      {/if}
      {#if fixedTempoWave.active}
        {@render item('x', t('Выйти из режима темпа'), () => fixedTempoWave.stop())}
      {:else if fixedTempoWave.status === 'loading'}
        {@render item('x', t('Отменить подбор по темпу'), () => { fixedTempoWave.stop(); if (toast.text === t('Ищу треки в этом темпе…')) toast.hide() })}
      {:else if canWave && !offline.on}
        {@render item('waveform', t('В темпе трека'), () => void startFixedTempo(opened.track))}
      {/if}
      {#if isMissingLocal(opened.track)}
        {@const query = servicesQuery(opened.track)}
        {@render item('search', t('Найти в сервисах'), () => ((search.query = query), router.go('search')))}
      {/if}
      <hr />
      {@render item('heart', liked ? t('Удалить из Любимых') : t('В Любимые'), () => library.toggleLike(opened.track), liked)}
      {#if wave.canReduce(opened.track)}
        {@render item('minus', t('Меньше такого'), () => wave.lessLike(opened.track))}
      {/if}
      {@render item('dislike', wave.isDisliked(opened.track.ref) ? t('Убрать из «Не нравится»') : t('Не нравится'), () => wave.dislike(opened.track), wave.isDisliked(opened.track.ref))}
      {#if main.key}
        <!-- вкус по артисту (у совместного трека — по главному): Чаще · Реже · Никогда -->
        <div class="taste">
          <small title={main.name}>{t('{name} в Sonar Mix', { name: main.name })}</small>
          <ArtistTasteSeg name={main.name} compact onpick={() => trackMenu.close()} />
        </div>
      {/if}
      {@render sub('playlists', 'playlistAdd', t('Добавить в плейлист'), () => enter('playlists'))}
      {#if opened.remove}
        {@render item('trash', t('Убрать из плейлиста'), opened.remove)}
      {/if}
      {@render sub('mood', 'hash', t('Настроение трека'), () => opened && openMoods(opened.track))}
      {#if opened.track.ref === player.current?.ref && player.bookmarkSource}
        {@render item('bookmark', t('Закладки трека'), () => { bookmarks = true })}
      {/if}
      {#if opened.track.ref === player.current?.ref && player.quality}
        {@render item('equalizer', t('Что реально играет'), () => { audioDetails = true })}
      {/if}
      {#if showVideo}
        {#if !remoteFlags.off('clips')}
          {@render sub('localVideo', 'video', t('Локальный видеофон'), () => enter('localVideo'))}
        {/if}
        {@render sub('youtube', 'link', windowsClipText('Ссылка на YouTube'), () => enter('youtube'))}
      {/if}
      {#if canPickSource}
        {@const tr = opened.track}
        {@render sub('source', 'headphones', t('Играть из'), () => openSources(tr))}
      {/if}
      {#each opened.track.artists.filter((a, i, all) => a.ref && all.findIndex(b => b.ref === a.ref) === i).slice(0, 3) as a (a.ref)}
        {@render item('user', opened.track.artists.length > 1 ? a.name : t('Перейти к исполнителю'), () => openRef(a.ref))}
      {/each}
      {#if opened.track.album?.ref}
        <!-- у файла с компьютера альбом без ref — страницы нет -->
        {@const album = opened.track.album}
        {@render item('disc', t('Перейти к альбому'), () => openRef(album.ref))}
      {/if}
      <hr />
      {#if canDownload}
        {@render sub('downloads', 'cloudDown', t('Скачать'), () => enter('downloads'))}
      {/if}
      {@render item('copy', t('Копировать название'), () => copy(`${opened.track.artist} — ${opened.track.title}`, t('Название скопировано')))}
      {#if canShare(opened.track)}
        {@render sub('share', 'share', t('Поделиться'), () => enter('share'))}
      {/if}
      {#if inbox.usable && !isLocalRef(opened.track.ref)}
        <!-- «Предложить в очередь» (docs/PACK_2.md §13): только друзьям и только с сервером -->
        {@render sub('suggest', 'queue', t('Предложить другу'), () => enterFriends('suggest'))}
      {/if}
      {#if opened.track.url}
        {@const url = opened.track.url}
        {@const name = byId(serviceOf(opened.track.ref))?.name ?? ''}
        {@render item('link', t('Ссылка на {service}', { service: t(name) }), () => copy(url, t('Ссылка скопирована')))}
      {/if}
    {:else if view === 'localVideo' && showVideo && !remoteFlags.off('clips')}
      <div class="video-tools"><LocalVideoControls trackRef={opened.track.ref} /></div>
    {:else if view === 'youtube' && showVideo}
      <div class="video-tools"><YouTubeLink trackRef={opened.track.ref} /></div>
    {:else if view === 'downloads'}
      {#if dl === 'done'}
        {@render item('trash', t('Удалить из скачанного'), () => downloads.remove([opened.track.ref]))}
      {:else if dl === 'queued' || dl === 'active'}
        <p class="none" role="status">{dl === 'active' ? t('Скачивается') : t('В очереди')}</p>
        {@render item('x', t('Отменить скачивание'), () => downloads.cancel([opened.track.ref]))}
      {:else if dl === 'unsupported'}
        <div class="item off" role="menuitem" aria-disabled="true">
          <Icon name="cloudDown" size={17} />
          <span>{t('Этот трек нельзя скачать')}</span>
        </div>
      {:else if canTrackFile}
        {@render item('cloudDown', t('Трек'), () => downloads.download([opened.track]))}
      {/if}
      {#if canCover}
        {@const tr = opened.track}
        {@render item('photo', t('Обложка'), () => saveCover(tr.cover_url, trackCoverName(tr)))}
      {/if}
      {#each artists as a (a.ref)}
        {@render item('user2', artists.length > 1 ? t('Скачать аватар: {name}', {name:a.name}) : t('Аватар исполнителя'), () => saveArtistAvatar(a.ref, a.name, a.avatar_url))}
      {/each}
    {:else if view === 'source'}
      {@const tr = opened.track}
      {#if sourcesFailed && sourcesFor === tr.ref}
        <p class="none" role="status">{t('Другие сервисы не ответили — попробуй ещё раз')}</p>
      {:else if sourcesFor !== tr.ref || !sources}
        <p class="none">{t('Ищем трек в других сервисах…')}</p>
      {:else if choices.length === 0}
        <p class="none">{t('В других сервисах этот трек не нашёлся')}</p>
      {:else}
        {#each choices as c (c)}
          {@const on = isChosen(c, sources.pinned)}
          <button class="item" role="menuitemradio" aria-checked={on} onclick={() => pickSource(tr, c)}>
            {#if c === 'auto'}
              <Icon name="waveform" size={17} />
            {:else}
              <span class="src"><SourceIcon service={c} size={17} plain /></span>
            {/if}
            <span>{sourceName(c)}{#if c === 'auto'}<small class="hint">{t('как решит Sonar')}</small>{/if}</span>
            {#if on}<Icon name="check" size={15} />{/if}
          </button>
        {/each}
      {/if}
    {:else if view === 'mood'}
      {@const tr = opened.track}
      {#if moodsFailed && moodsFor === tr.ref}
        <p class="none" role="status">{t('Не удалось загрузить настроение трека')}</p>
      {:else if moodsFor !== tr.ref || !moods}
        <p class="none">{t('Загрузка…')}</p>
      {:else}
        {@const on = moods}
        {#each MOOD_KEYS as k (k)}
          {@const checked = on.includes(k)}
          <button class="item" role="menuitemcheckbox" aria-checked={checked} onclick={() => flipMood(tr, k)}>
            <span>{moodLabel(k)}</span>
            {#if checked}<Icon name="check" size={15} />{/if}
          </button>
        {/each}
        <p class="none">{t('Sonar Mix и умные плейлисты верят тегу сильнее жанра')}</p>
      {/if}
    {:else if view === 'suggest'}
      {@const tr = opened.track}
      <div class="lists">
        {#if loadingFriends}
          <p class="none" role="status">{t('Загружаю…')}</p>
        {:else if friends.trouble || friends.list === null}
          <p class="none" role="status">{t('Не удалось загрузить друзей')}</p>
          <button class="item" role="menuitem" onclick={loadFriends}>{t('Повторить')}</button>
        {:else}
          {#each friends.list as f (f.username)}
            {@render item('user', f.display_name || '@' + f.username, () => inbox.suggest(f.username, f.display_name || '@' + f.username, tr))}
          {:else}
            <p class="none">{t('Друзей пока нет')}</p>
          {/each}
        {/if}
      </div>
    {:else if view === 'share'}
      {@const tr = opened.track}
      {@render item('link', t('Ссылкой'), () => shareTrack(tr))}
      {#if dmLive.usable && !isLocalRef(tr.ref)}
        <!-- личные сообщения (docs/DM.md): только вошедшим и не в офлайне -->
        {@render sub('send', 'user', t('Отправить другу'), () => enterFriends('send'))}
      {/if}
    {:else if view === 'send'}
      {@const tr = opened.track}
      <div class="lists">
        {#if loadingFriends}
          <p class="none" role="status">{t('Загружаю…')}</p>
        {:else if friends.trouble || friends.list === null}
          <p class="none" role="status">{t('Не удалось загрузить друзей')}</p>
          <button class="item" role="menuitem" onclick={loadFriends}>{t('Повторить')}</button>
        {:else}
          {#each friends.list as f (f.username)}
            {@const name = f.display_name || '@' + f.username}
            {@render item('user', name, () => sendToFriend(f.username, name, tr))}
          {:else}
            <p class="none">{t('Друзей пока нет')}</p>
          {/each}
        {/if}
      </div>
    {:else}
      <form class="new" onsubmit={(e) => (e.preventDefault(), createWithTrack())}>
        <input placeholder={t('Новый плейлист…')} bind:value={newName} spellcheck="false" />
        <button type="submit" aria-label={t('Создать')} title={t('Создать')} disabled={!newName.trim()}><Icon name="plus" size={16} /></button>
      </form>
      <div class="lists">
        {#each playlists as p (p.id)}
          {@const reason = library.additionIssue(p, 1)}
          {#if reason}
            <button class="item unavailable" role="menuitem" disabled title={p.name}>
              <Icon name="lock" size={17} /><span>{p.name}<small>{reason}</small></span>
            </button>
          {:else}
            {@render item('music', p.name, () => library.addToPlaylist(p, [opened.track], opened.canAct))}
          {/if}
        {:else}
          <p class="none">{t('Своих плейлистов пока нет')}</p>
        {/each}
      </div>
    {/if}
      </div>
      {/key}
    </div>
  </div>
{/each}

<style>
  .menu {
    position: fixed;
    z-index: 58; /* выше всплывашки обновления (55), ниже тостов (60) */
    padding: 6px;
    border-radius: var(--radius-l);
    background: var(--surface-0-solid);
    color: var(--text);
    border: 1px solid var(--border-strong);
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.55);
    box-sizing: border-box;
    display: flex;
    flex-direction: column;
    visibility: hidden;
    overflow: hidden;
    width: min(268px, calc(100vw - 16px));
    max-height: calc(100dvh - 16px);
  }
  .contents { display: flow-root; }
  .head {
    display: flex;
    gap: 10px;
    align-items: center;
    flex: none;
    padding: 4px 6px 6px;
  }
  .svc {
    display: grid;
    flex: none;
    align-self: flex-start;
    margin-left: auto;
    padding-left: 4px;
  }
  .why {
    display: flex;
    gap: 10px;
    align-items: flex-start;
    margin: 2px 4px 6px;
    padding: 8px 10px;
    border-radius: var(--radius-s);
    background: color-mix(in srgb, var(--accent) 10%, transparent);
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.4;
  }
  .why :global(svg) {
    flex: none;
    margin-top: 1px;
    color: var(--accent);
  }
  .why span {
    display: grid;
    gap: 1px;
    min-width: 0;
  }
  .why small {
    color: var(--text-2);
    font-size: calc(11px * var(--fs, 1));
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
  .meta > span,
  small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
  }
  small b {
    color: var(--text-2);
  }
  .taste {
    display: grid;
    gap: 6px;
    padding: 6px 10px 8px;
  }
  .taste small {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .taste :global(.seg) {
    display: flex;
  }
  .taste :global(.seg button) {
    flex: 1;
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
    min-height: 32px;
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
  .item:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .item:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .item.unavailable {
    opacity: 1;
    height: auto;
    padding-block: var(--sp-2);
  }
  .item.unavailable small {
    display: block;
    color: var(--text-2);
    white-space: normal;
    font-size: var(--fs-meta);
  }
  .item span.src {
    flex: none;
    display: grid;
    place-items: center;
    width: 17px;
  }
  .item .hint {
    margin-left: 8px;
    color: var(--text-2);
    font-size: var(--fs-meta);
  }
  .item.selected,
  .item[aria-checked='true'] {
    color: var(--text);
  }
  .item.selected > :global(svg:first-child),
  .item[aria-checked='true'] > :global(svg:last-child) {
    color: var(--accent);
  }
  .item:focus-visible { outline: 2px solid var(--text); outline-offset: -2px; }
  .item.off {
    opacity: 0.5;
    cursor: default;
  }
  .item.off.held {
    padding-block: var(--sp-2);
    opacity: 1;
  }
  .held span {
    white-space: normal;
    overflow-wrap: anywhere;
    line-height: 1.35;
  }
  .item.off:hover {
    background: none;
    color: var(--text-2);
  }
  .back {
    flex: none;
    color: var(--text);
    font-weight: 600;
  }
  .new {
    display: flex;
    gap: 6px;
    margin: 4px 4px 6px;
  }
  .new input {
    flex: 1;
    min-width: 0;
    height: 34px;
    padding: 0 12px;
    border-radius: var(--radius-s);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    outline: none;
    user-select: text;
  }
  .new input:focus {
    border-color: var(--border-strong);
  }
  .new button {
    display: grid;
    place-items: center;
    width: 34px;
    border-radius: var(--radius-s);
    background: var(--accent);
    color: var(--accent-ink);
  }
  .new button:disabled {
    opacity: 0.35;
  }
  .video-tools { display: grid; padding: 8px; min-width: 0; }
  .scroll::-webkit-scrollbar { display: none; }
  .scroll {
    scrollbar-width: none;
    min-height: 0;
    overflow: auto;
    overscroll-behavior: contain;
  }
  .none {
    margin: 6px 10px 8px;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
  }
</style>
