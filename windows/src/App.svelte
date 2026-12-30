<script lang="ts">
  import { backLayer, hasLayer } from './lib/focus-layer'
  import { clearFx } from './lib/fx-layer'
  import SidePane from './app/SidePane.svelte'
  import { sidePane } from './app/side-pane.svelte'
  import Rail from './app/Rail.svelte'
  import NotchNav from './app/NotchNav.svelte'
  import TitleBar from './app/TitleBar.svelte'
  import NavCorner from './app/NavCorner.svelte'
  import LogoMark from './components/LogoMark.svelte'
  import { lang, t } from './lib/i18n.svelte'
  import WindowControls from './app/WindowControls.svelte'
  import SearchBar from './app/SearchBar.svelte'
  import MiniPlayer from './app/MiniPlayer.svelte'
  import { router, type Page } from './app/router.svelte'
  import Home from './pages/Home.svelte'
  import Library from './pages/Library.svelte'
  import Search from './pages/Search.svelte'
  import Player from './pages/Player.svelte'
  import { scaleShortcut } from './lib/window-scale'
  import { setWindowScale } from './lib/window-scale.svelte'
  import SettingsPanel from './pages/SettingsPanel.svelte'
  import { settingsPanel } from './pages/settings-section.svelte'
  import PlaylistPage from './pages/PlaylistPage.svelte'
  import SmartPlaylistPage from './pages/SmartPlaylistPage.svelte'
  import SmartEditor from './app/smart/SmartEditor.svelte'
  import { isSmartId } from './lib/smart'
  import ArtistPage from './pages/ArtistPage.svelte'
  import AlbumPage from './pages/AlbumPage.svelte'
  import ProfilePage from './pages/ProfilePage.svelte'
  import FriendLikesPage from './pages/FriendLikesPage.svelte'
  import ImportPage from './pages/ImportPage.svelte'
  import SharedListPage from './pages/SharedListPage.svelte'
  import DupesPage from './pages/DupesPage.svelte'
  import MixPage from './pages/MixPage.svelte'
  import SocialPage from './pages/SocialPage.svelte'
  import CommunityPage from './pages/CommunityPage.svelte'
  import FriendsPage from './pages/FriendsPage.svelte'
  import UserPage from './pages/UserPage.svelte'
  import TrackMenu from './app/TrackMenu.svelte'
  import PlaylistMenu from './app/PlaylistMenu.svelte'
  import ConfirmDialog from './app/ConfirmDialog.svelte'
  import SetBuilder from './app/SetBuilder.svelte'
  import QuickOpen from './app/QuickOpen.svelte'
  import RecapViewer from './app/RecapViewer.svelte'
  import Toast from './app/Toast.svelte'
  import InboxCard from './app/InboxCard.svelte'
  import Tooltip from './app/Tooltip.svelte'
  import UpdatePopup from './app/UpdatePopup.svelte'
  import CrashNotice from './app/CrashNotice.svelte'
  import Onboarding from './app/onboarding/Onboarding.svelte'
  import { account } from './lib/account.svelte'
  import { updater } from './lib/updater.svelte'
  import { listen } from '@tauri-apps/api/event'
  import { invoke } from '@tauri-apps/api/core'
  import { api, onServicesChanged } from './lib/api'
  import { search as searchState } from './app/search.svelte'
  import { trackMenu } from './lib/menu.svelte'
  import SignIn from './components/account/SignIn.svelte'
  import { admitsInstalledBuild, InstalledBuildGate, type InstalledAccess, type InstalledAccessView } from './lib/installed-build-access'
  import { installedBuildText } from './lib/installed-build-text'
  import { action } from './lib/actions'
  import { watchSettingsProfiles } from './lib/settings-profile-live'
  import { watchProfileV2Scope, type ProfileV2Overlay } from './lib/settings-profile-v2-live'
  import { importScopeEpoch, invalidateImportScope, onImportScopeChange } from './lib/import-scope'
  import { watchSharedLinks } from './lib/track-link-live'
  import { afterWorkspacePaint } from './lib/workspace-start'
  import { isMac } from './lib/desktop-platform'
  import { isTauri, toggleMaximizeWindow } from './lib/tauri'
  import { nativeMacAudio } from './player/mac-output'
  import { mini } from './lib/mini.svelte'
  import { watchQueueFiles } from './player/queue-files'
  import { startThumbbar } from './lib/thumbbar.svelte'
  import { reupload } from './lib/reupload.svelte'
  import { startObsFeed } from './lib/obs-feed.svelte'
  import { library } from './lib/library.svelte'
  import { onMount, tick, untrack } from 'svelte'
  import { initScRelogin } from './lib/sc-relogin'
  import { player } from './player/player.svelte'
  import FullPlayer from './player/FullPlayer.svelte'
  import BlendDebug from './player/BlendDebug.svelte'
  import { lyrics } from './lyrics/lyrics.svelte'
  import { blendAnalysis } from './player/blend/analyze.svelte'
  import { party } from './player/blend/party.svelte'
  import { blendRatings } from './player/blend/ratings.svelte'
  import { telemetry } from './lib/telemetry.svelte'
  import { reliability } from './lib/reliability.svelte'
  import { initRemoteFlags } from './lib/remote-flags.svelte'
  import { wave } from './player/my-wave.svelte'
  import { autoplay } from './player/autoplay.svelte'
  import { initTrackFx } from './lib/track-fx.svelte'
  import { theme } from './theme/theme.svelte'
  import { settings } from './lib/settings.svelte'
  import { isShutter, openMode, placeTabs } from './lib/settings-open'
  import { hotkeys } from './lib/hotkeys.svelte'
  import { remote } from './lib/remote.svelte'
  import { slide } from './lib/motion'
  import { cardCut } from './lib/notch'
  import { floating } from './lib/floating'
  import { offline } from './lib/offline.svelte'
  import { downloads } from './lib/downloads.svelte'
  import { watchDownloadPressure } from './lib/download-pressure.svelte'
  import { observeDownloadLink } from './lib/download-link'
  import { sharedLive } from './lib/list-share-live.svelte'
  import { dmLive } from './lib/dm/dm-live.svelte'
  import { groups } from './lib/groups/groups-live.svelte'
  import { inbox } from './lib/inbox.svelte'
  import { watchSocialChanges } from './lib/social-watch'
  import { roomLive } from './lib/rooms/room-live.svelte'

  const pages = {
    home: Home,
    library: Library,
    search: Search,
    player: Player,
    playlist: PlaylistPage,
    artist: ArtistPage,
    album: AlbumPage,
    profile: ProfilePage,
    import: ImportPage,
    shared: SharedListPage,
    dupes: DupesPage,
    mix: MixPage,
    social: SocialPage,
    community: CommunityPage,
    friends: FriendsPage,
    user: UserPage,
    'friend-likes': FriendLikesPage,
  }
  /** Строка поиска — только на странице поиска (на главной её нет, решение владельца). */
  const withSearch: Page[] = ['search']
  /** Страницы со своей шапкой в верхней строке (вкладки медиатеки): кнопки окна
   *  висят поверх справа, а страница начинается от самого верха. */
  const ownHeader: Page[] = ['library']
  /** Страницы, где шапка стоит на месте, а прокручивается только список треков. */
  const fixedPages: Page[] = ['playlist', 'mix']
  /** Строки поиска нет — кнопки окна висят поверх в углу, страница начинается от самого верха. */
  const floatHeader = $derived(ownHeader.includes(router.page) || !withSearch.includes(router.page))

  /** Умный плейлист (`sm_…`) — та же страница «playlist», но своя: треки считают правила. */
  const Current = $derived(router.page === 'playlist' && isSmartId(router.param) ? SmartPlaylistPage : pages[router.page])
  let scroller: HTMLElement | undefined = $state()
  let island: HTMLElement | undefined = $state()
  let notchEl: HTMLElement | undefined = $state()
  let islandW = $state(0)

  let accessView = $state<InstalledAccessView>(isTauri ? { kind: 'checking' } : { kind: 'disabled' })
  const hasBuildAccess = $derived(admitsInstalledBuild(accessView))
  let limitedLink = $state(false)
  onMount(() => observeDownloadLink(navigator, limited => { limitedLink = limited }))
  const limitedDownloads = $derived(limitedLink || player.loading)
  let yieldDownloads = $state(false)
  onMount(() => watchDownloadPressure(player, hold => { yieldDownloads = hold }))
  const nextDownload = $derived(player.nextDownloadRef)
  $effect(() => {
    if (isTauri && hasBuildAccess) {
      void api.downloadsSchedule(limitedDownloads, nextDownload, yieldDownloads).catch(() => console.warn('Не обновлён порядок скачивания'))
    }
  })
  const accessText = $derived(installedBuildText[lang()])
  let accessStarted = $state(false)
  let workspacePainted = $state(false)
  let libraryMeasured = false
  $effect(() => {
    if (!isTauri || !hasBuildAccess || workspacePainted) return
    return afterWorkspacePaint(() => {
      if (!hasBuildAccess) return
      performance.mark('sonar-interactive')
      workspacePainted = true
      void library.load()
    })
  })
  $effect(() => {
    // Загрузка могла начаться по явному переходу в библиотеку раньше фоновой задачи.
    if (!workspacePainted || !hasBuildAccess || libraryMeasured || !library.ready) return
    libraryMeasured = true
    performance.mark('sonar-library-ready')
    untrack(() => void pruneAfterStart?.())
  })
  let pruneAfterStart: (() => Promise<void>) | undefined
  let startWorkspace: (() => void) | undefined
  let refreshProfileScope: (() => void) | undefined
  const accessScope = () => `${account.sessionGeneration}:${account.signedIn ? account.user?.id ?? '?' : 'guest'}`
  const buildGate = new InstalledBuildGate(
    () => invoke<InstalledAccess>('installed_build_access'),
    (next) => {
      const allowed = admitsInstalledBuild(next)
      player.setInstalledBuildBlocked(!allowed)
      mini.setInstalledBuildBlocked(!allowed)
      remote.setInstalledBuildBlocked(!allowed)
      accessView = next
      if (allowed) startWorkspace?.()
    },
  )
  $effect(() => { if (isTauri && hasBuildAccess) return watchQueueFiles() })
  const checkBuild = () => { if (isTauri && accessStarted) buildGate.refresh(accessScope()) }
  $effect(() => {
    if (!isTauri || !accessStarted) return
    const scope = accessScope()
    // reconnect/explicit offline change; network gates remain enforced in the native command
    void offline.on
    untrack(() => buildGate.refresh(scope))
  })

  onMount(watchSocialChanges)
  // Invalidate even while the Search page is not mounted. Same visible account name is not an epoch.
  onMount(() => onServicesChanged(() => { searchState.invalidateServices(); trackMenu.close() }))

  // ЛС и входящие от друзей: вошли / вышли из офлайна — свежие треды, счётчик и предложения (dm-live, inbox)
  $effect(() => {
    if (hasBuildAccess && account.signedIn && !offline.on) untrack(() => {
      void dmLive.load()
      void inbox.load()
      void groups.load()
    })
  })

  $effect(() => {
    // Account refresh can establish the native account proof without changing the user ID.
    if (!isTauri || !account.user) return
    untrack(() => refreshProfileScope?.())
  })

  onMount(() => {
    void settings.load()
    offline.init()
    let disposed = false
    const nativeNotices = new Set<string>()
    const nativeUnlisten = isTauri ? listen<string>('settings-profile-v2:scope-invalidated', event => {
      if (disposed || !event.payload || nativeNotices.has(event.payload)) return
      nativeNotices.add(event.payload)
      if (nativeNotices.size > 32) nativeNotices.delete(nativeNotices.values().next().value!)
      // Erase previews and scoped values now. The guarded probe returns no settings at all while native is Unknown.
      invalidateImportScope()
    }).catch(() => undefined) : Promise.resolve(undefined)
    let localStatusReady!: () => void
    let localStatusFailed!: (error: unknown) => void
    const localStatus = new Promise<void>((ready, failed) => { localStatusReady = ready; localStatusFailed = failed })
    const accountInit = account.init(localStatusReady)
    const accountReady = accountInit.catch(error => { localStatusFailed(error) })
    const unwatchProfile = isTauri ? watchProfileV2Scope({
      accountReady: localStatus,
      scopeEpoch: importScopeEpoch,
      onScopeChange: onImportScopeChange,
      load: () => invoke<ProfileV2Overlay>('settings_profile_v2_effective'),
      accept: overlay => settings.replaceProfileOverrides(overlay),
    }) : undefined
    refreshProfileScope = unwatchProfile?.refresh
    let started = false
    let stopWorkspace: (() => void) | undefined
    pruneAfterStart = async () => {
      await unwatchProfile?.firstScope
      const scopeToken = settings.verifiedProfileStamp()
      if (disposed || !hasBuildAccess || !scopeToken || offline.on) return
      await invoke('prune_old_lyrics', { scopeToken }).catch(() => {})
    }
    startWorkspace = () => {
      if (started || disposed) return
      started = true
      stopWorkspace = startAllowedWorkspace(accountReady, unwatchProfile?.firstScope)
      if (!isTauri) void library.load()
    }
    if (isTauri) {
      player.setInstalledBuildBlocked(true)
      mini.setInstalledBuildBlocked(true)
      remote.setInstalledBuildBlocked(true)
    } else startWorkspace()
    accessStarted = true
    return () => {
      pruneAfterStart = undefined
      if (started) {
        stopWorkspace?.()
        dmLive.stopGlobal()
        groups.stopGlobal()
        inbox.stopGlobal()
        roomLive.stopGlobal()
      }
      player.roomCommandHook = null
      disposed = true; refreshProfileScope = undefined; unwatchProfile?.(); buildGate.dispose()
      void nativeUnlisten.then(stop => stop?.())
    }
  })

  function startAllowedWorkspace(accountReady: Promise<void>, profileReady?: Promise<boolean>) {
    sharedLive.init()
    void dmLive.listenGlobal()
    void groups.listenGlobal()
    void inbox.listenGlobal()
    player.roomCommandHook = (context, cmd, ms) => roomLive.transport(cmd, context, ms)
    void roomLive.listenGlobal()
    downloads.init()
    player.init(profileReady)
    if (isTauri) void accountReady.catch(() => {}).then(watchSharedLinks).catch(() => {})
    if (isTauri) void accountReady.catch(() => {}).then(() => watchSettingsProfiles(profileReady)).catch(() => {})
    wave.init()
    autoplay.init()
    initTrackFx()
    theme.init()
    lyrics.init()
    blendAnalysis.init()
    party.init()
    blendRatings.init(() => player.blend.done)
    // суточная обезличенная сводка Sonar Mix и сведения (privacy.improve_mix, lib/telemetry.svelte.ts)
    telemetry.init(() => player.blend.done)
    blendRatings.onRated = (d, score) => telemetry.blendRated(d, score)
    player.blend.onFallback = (stat) => telemetry.blendFallback(stat)
    // добровольная статистика запусков и сбоев (system.reliability_consent, lib/reliability.svelte.ts)
    reliability.init()
    // дистанционное отключение функций (сведение; lib/remote-flags.svelte.ts): состояние из файла, запрос при запуске и раз в 30 минут
    initRemoteFlags()
    updater.init()
    hotkeys.init()
    remote.init()
    const stopMini = mini.start()
    reupload.start()
    // SoundCloud: ключи не починились — плашка «Войди в SoundCloud заново»
    initScRelogin()
    // «Тише во время звонков» (calls.rs): микрофон занят другим приложением — музыка стихает
    let stopped = false, receivedCall = false
    const callEvents = isTauri ? listen<boolean>('call:active', e => {
      receivedCall = true
      if (!stopped) player.setCall(e.payload)
    }).catch(() => undefined) : undefined
    if (nativeMacAudio) void callEvents?.then(async stop => {
      if (!stop || stopped || receivedCall) return
      // Если во время запроса пришло событие, оно свежее исходного состояния.
      const active = await invoke<boolean>('mac_call_active')
      if (!stopped && !receivedCall) player.setCall(active)
    }).catch(() => {})
    const thumbbar = isTauri && !isMac ? setTimeout(() => void startThumbbar(), 1500) : undefined
    startObsFeed()
    return () => {
      stopped = true
      clearTimeout(thumbbar)
      void callEvents?.then(stop => stop?.())
      stopMini?.()
    }
  }

  // При повороте окна фокус остаётся внутри того же экземпляра плеера.
  $effect.pre(() => {
    if (!lyrics.fullscreen) return
    const opener = document.activeElement
    return () => {
      void tick().then(() => {
        if (!lyrics.fullscreen && !hasLayer() && opener instanceof HTMLElement && opener.isConnected &&
          (document.activeElement === document.body || document.activeElement?.closest('.fs'))) {
          opener.focus({preventScroll:true})
        }
      })
    }
  })

  /** Боковые кнопки мыши: «назад» (button 3) и «вперёд» (button 4). В полноэкранном
   *  плеере «назад» сворачивает его. mousedown гасим, чтобы WebView не трогал свою историю. */
  function mouseNav(e: MouseEvent) {
    if (e.button !== 3 && e.button !== 4) return
    // A nested list's outside-mousedown must not dismiss it before Back on mouseup.
    e.stopImmediatePropagation()
    e.preventDefault()
    if (e.type !== 'mouseup') return
    if (e.button === 3 ? backLayer() : hasLayer()) return
    if (e.button === 3) {
      if (lyrics.fullscreen) {
        // Тот же путь, что у Escape, в том числе у вложенного меню, обложки и очереди.
        const target = document.activeElement ?? window
        target.dispatchEvent(new KeyboardEvent('keydown', { key:'Escape', bubbles:true, cancelable:true }))
      }
      else if (settingsPanel.open) settingsPanel.close()
      else router.back()
    } else if (!lyrics.fullscreen && !settingsPanel.open) router.forward()
  }

  // Экономия ресурсов (`system.power_saving`): окно свёрнуто (или в фоне) — фоновые анимации и
  // визуализатор на паузе (класс .idle на <html>).
  let hidden = $state(document.hidden)
  let previousPage = ''
  let hadSettings = false
  $effect(() => {
    const page = router.page
    if (previousPage === 'player' && page !== 'player') action('close player')
    action(`screen ${page}`)
    previousPage = page
  })
  $effect(() => {
    if (settingsPanel.open) {
      action(`screen ${settingsPanel.tab}`)
      action(`settings ${settingsPanel.sub}`)
    } else if (hadSettings) action('close settings')
    hadSettings = settingsPanel.open
  })
  $effect(() => action(hidden ? 'background' : 'foreground'))
  $effect(() => action(offline.on ? 'offline' : 'online'))
  let focused = $state(document.hasFocus())
  $effect(() => {
    const mode = settings.get('system.power_saving')
    const idle = mode === 'minimized' ? hidden : mode === 'background' ? hidden || !focused : false
    document.documentElement.classList.toggle('idle', idle)
  })

  // Панель справа — настройки зеркально: выезжают справа, окно уходит влево с наклоном в другую сторону
  $effect(() => {
    document.documentElement.classList.toggle('side-right', tabsAt === 'right')
  })

  // Вкладки: подстройка цвета под страницу и автоскрытие панелей, когда мышь замерла на 3 с
  $effect(() => {
    const root = document.documentElement
    root.classList.toggle('tabs-adapt', settings.get('tabs.adapt'))
    const hide = settings.get('tabs.autohide')
    root.classList.toggle('tabs-autohide', hide)
    if (!hide) return root.classList.remove('ui-still')
    let timer: ReturnType<typeof setTimeout> | undefined
    const wake = () => {
      root.classList.remove('ui-still')
      clearTimeout(timer)
      timer = setTimeout(() => root.classList.add('ui-still'), 3000)
    }
    wake()
    window.addEventListener('mousemove', wake, { passive: true })
    window.addEventListener('keydown', wake)
    return () => {
      clearTimeout(timer)
      window.removeEventListener('mousemove', wake)
      window.removeEventListener('keydown', wake)
      root.classList.remove('ui-still')
    }
  })

  // Строка нижнего плеера живёт, пока он на экране, — и пока доигрывает анимация ухода. Раньше она
  // схлопывалась сразу, и плеер обрывался вместо плавного ухода (жалоба владельца 2026-11-17).
  let slotUp = $state(false)
  // плавающая панель вкладок парит над окном где угодно — сетка окна как без панели
  const style = $derived(settings.get('tabs.style'))
  const floatTabs = $derived(style === 'floating')
  // «Чёлка» — разделы в выемке карточки, боковой колонки нет; «Вкладки в заголовке» — полоса над карточкой (COMMUNITY Э2)
  const notchTabs = $derived(style === 'notch')
  const titleTabs = $derived(style === 'titlebar')
  /** Где на деле стоят вкладки: «Чёлка» и плавающая — как слева (колонка 0), заголовок — как сверху. */
  const tabsAt = $derived(placeTabs(settings.get('tabs.position'), style))
  /** Вкладки сверху или снизу — настройки шторкой, окно стоит на месте (SettingsPanel, lib/settings-open). */
  const shutter = $derived(isShutter(openMode(settings.get('tabs.position'), style)))
  const away = $derived(settingsPanel.open && !shutter)
  const veiled = $derived(settingsPanel.open && shutter)
  // настройки открылись посреди смены трека — эффекты слоя (кольца, дуга) не остаются поверх панели
  // и пока они открыты, класс `settings-open` на <html>: слой эффектов (z 10000, над всем) рисует
  // только внутри панели (`data-fx-panel`) — кольца и дуга смены трека не просвечивают сквозь неё,
  // а примеры «Показать» в Стиле работают (баг владельца 2026-12-12, RELEASE_1.0 §Б1, lib/fx-layer.ts `visible`)
  $effect(() => {
    if (settingsPanel.open) clearFx()
    document.documentElement.classList.toggle('settings-open', settingsPanel.open)
  })
  function slotAlive(node: HTMLElement) {
    slotUp = true
    // высота мини-плеера — для «Скрытия элементов»: карточка растягивается ровно на его место
    const root = document.documentElement
    const ro = new ResizeObserver(() => root.style.setProperty('--mini-h', `${node.offsetHeight}px`))
    ro.observe(node)
    return {
      destroy: () => {
        slotUp = false
        ro.disconnect()
      },
    }
  }

  function onKey(e: KeyboardEvent) {
    if (e.defaultPrevented || hasLayer()) return
    if (isMac && e.metaKey && e.ctrlKey && !e.altKey && !e.shiftKey && e.code === 'KeyF') {
      e.preventDefault()
      if (!e.repeat) void toggleMaximizeWindow()
      return
    }
    const scale = hotkeys.suspended ? undefined : scaleShortcut(e, settings.get('appearance.scale_window'))
    if (scale !== undefined) {
      e.preventDefault()
      setWindowScale(scale)
      return
    }
    if (e.key === 'Escape' && settingsPanel.open && !lyrics.fullscreen) return settingsPanel.close()
    // сочетания из Приложение → Клавиши внутри окна (по всей системе их ставит Rust)
    hotkeys.handleKey(e)
  }

  $effect(() => {
    router.key
    scroller?.scrollTo({ top: 0 })
  })
  /** Правая панель «Очередь / Текст» — только когда есть трек и не открыт большой плеер. */
  const paneOn = $derived(sidePane.open && !!player.current && router.page !== 'player')
</script>

<svelte:window onmousedowncapture={(e) => hasBuildAccess && mouseNav(e)} onmouseupcapture={(e) => hasBuildAccess && mouseNav(e)} onkeydowncapture={(e) => hasBuildAccess && !hasLayer() && hotkeys.handleSpace(e)} onkeydown={(e) => hasBuildAccess && onKey(e)} onkeyup={(e) => hasBuildAccess && hotkeys.handleKeyUp(e)} onfocus={() => { focused = true; checkBuild() }} onblur={() => (focused = false)} ononline={checkBuild} />
<svelte:document onvisibilitychange={() => { hidden = document.hidden; if (!hidden) checkBuild() }} />

{#if hasBuildAccess}
<SettingsPanel />

<div class="stage">
<div class="shell tabs-{tabsAt} tstyle-{style} mini-{settings.get('mini.position')}" class:away class:solo={!slotUp} inert={settingsPanel.open || lyrics.fullscreen} style:--island-w={islandW ? `${islandW}px` : null}>
  {#if tabsAt === 'top' && !floatTabs && !titleTabs}
    <!-- островок вкладок сверху узкий — окно таскается и за пустое место вокруг него -->
    <div class="top-drag" data-tauri-drag-region></div>
  {/if}
  {#if titleTabs}
    <TitleBar />
  {:else if !notchTabs}
    <Rail />
  {/if}

  <!-- панель сверху и заголовок — кнопки окна в полосе, карточке вырез не нужен; «Чёлка» — выемка по центру + угол -->
  <main
    class="card"
    inert={veiled}
    class:own-head={floatHeader}
    class:fixed-page={fixedPages.includes(router.page)}
    class:notched={notchTabs}
    use:cardCut={notchTabs ? { center: notchEl, corner: island } : tabsAt === 'top' && !floatTabs ? {} : { corner: island }}
  >
    {#if notchTabs}
      <!-- полоса выемки: слева знак (на Главную), остальное — за неё окно таскается -->
      <div class="band" data-tauri-drag-region>
        <button class="band-logo press" aria-label={t('Главная')} title={t('Главная')} onclick={() => { settingsPanel.close(); router.go('home') }}>
          <LogoMark size={24} />
        </button>
      </div>
    {/if}
    {#if floatHeader && !notchTabs}<div class="drag-strip" data-tauri-drag-region></div>{/if}
    <header class="top" data-tauri-drag-region>
      {#if withSearch.includes(router.page)}
        <SearchBar sourcesOnly={titleTabs} />
      {/if}
      <div class="spacer" data-tauri-drag-region></div>
    </header>

    <div class="scroll" class:with-pane={paneOn} bind:this={scroller}>
      {#key router.key}
        <div class="page">
          <Current />
        </div>
      {/key}
    </div>
    {#if paneOn}
      <div class="pane-slot"><SidePane /></div>
    {/if}
  </main>
  <!-- кнопки окна в своём островке, карточка под ним вырезана (lib/notch); в «Чёлке» там же настройки и аватар -->
  {#if !titleTabs}
    <div class="island" class:with-corner={notchTabs} bind:this={island} bind:clientWidth={islandW} data-tauri-drag-region>
      {#if notchTabs}<NavCorner />{/if}
      <WindowControls history />
    </div>
  {/if}
  {#if notchTabs}
    <div class="notch-slot"><NotchNav bind:el={notchEl} /></div>
  {/if}

  <!-- пока ничего не играло — плеера снизу нет, главная на весь экран; появился трек — плеер выезжает -->
  {#if settings.get('mini.style') !== 'off' && player.current && router.page !== 'player'}
    <div class="player-slot" inert={veiled} transition:slide={{ duration: 280 }} use:slotAlive use:floating={settings.get('mini.position') === 'floating'}>
      <MiniPlayer />
    </div>
  {/if}
</div>
{#if away}
  <!-- клик по отъехавшему окну закрывает настройки (у шторки — своя вуаль в SettingsPanel) -->
  <button class="back-to-app" aria-label={t('Закрыть настройки')} onclick={() => settingsPanel.close()}></button>
{/if}
</div>

{#if lyrics.fullscreen}
  <FullPlayer />
{/if}

<TrackMenu />
<PlaylistMenu />
<ConfirmDialog />
<SetBuilder />
<SmartEditor />
<QuickOpen />
<RecapViewer />
<UpdatePopup />
<CrashNotice />
<Onboarding />
<InboxCard />
<Toast />
<BlendDebug />
<Tooltip />
{:else}
  <main class="build-gate">
    <header class="build-gate-controls" data-tauri-drag-region><WindowControls /></header>
    <section class="build-gate-panel" aria-labelledby="build-access-title">
      <LogoMark size={36} />
      {#if accessView.kind === 'checking'}
        <h1 id="build-access-title" role="status">{accessText.checking}</h1>
      {:else}
        <h1 id="build-access-title" role="status">{accessView.kind === 'unavailable' ? accessText.offline : accessText.denied}</h1>
        {#if !account.signedIn && accessView.kind === 'denied' && accessView.reason === 'sign_in_required'}
          <p>{accessText.signIn}</p>
          <SignIn />
        {/if}
        <div class="build-gate-actions">
          <button onclick={checkBuild}>{accessText.retry}</button>
          {#if offline.on}<button onclick={() => offline.set(false)}>{t('Выключить офлайн-режим')}</button>{/if}
          {#if account.signedIn && accessView.kind === 'denied'}
            <button onclick={() => void account.logout()}>{accessText.switchAccount}</button>
          {/if}
          <button onclick={() => void api.openUrl('https://try-sonar.ru/downloads/release/Sonar-setup.exe').catch(() => {})}>{accessText.recovery}</button>
        </div>
      {/if}
    </section>
  </main>
{/if}

<style>
  .build-gate {
    display: grid;
    grid-template-rows: auto 1fr;
    min-height: 100dvh;
    background: var(--bg);
  }
  .build-gate-controls { display: flex; justify-content: flex-end; min-height: 40px; }
  .build-gate-panel {
    place-self: center;
    display: grid;
    justify-items: center;
    gap: var(--sp-3);
    max-width: 430px;
    padding: var(--sp-5);
    text-align: center;
  }
  .build-gate-panel h1 { font-size: var(--fs-sub); margin: 0; }
  .build-gate-panel p { margin: 0; color: var(--text-3); }
  .build-gate-actions { display: flex; justify-content: center; flex-wrap: wrap; gap: var(--sp-2); }
  .build-gate-actions button { padding: var(--sp-2) var(--sp-3); border-radius: var(--radius-l); background: var(--plate); }
  .build-gate-actions button:focus-visible { outline: 2px solid currentColor; outline-offset: 3px; }

  /* Открытие настроек (PLATFORMS.md, pc/Screenshot_30..32): окно уезжает вправо на ширину панели
     и поворачивается вглубь на ~15° (левый край дальше), затемняется; панель слева — плоская.
     Панель — почти во всё окно (NEXT_PROMPT «Этап 0» п. 6): от окна остаётся полоска, за неё
     окно и возвращается. Вкладки сверху/снизу — шторка, см. SettingsPanel. */
  :global(:root) {
    --settings-w: clamp(420px, calc(100vw - 180px), 1180px);
    /* окно и панель едут одним движением (пружина: damping 28, stiffness 240) */
    --settings-t: 0.52s;
    --settings-ease: cubic-bezier(0.2, 0.9, 0.25, 1);
  }
  .stage {
    position: relative;
    /* выше панели настроек (z 30): закрыто — окно её прячет, открыто — уезжает и показывает */
    z-index: 31;
    height: 100vh;
    perspective: 1800px;
    perspective-origin: 30% 50%;
    overflow: hidden;
    /* сама сцена прозрачна для мыши — иначе перекроет панель, клики ловят окно и «назад» */
    pointer-events: none;
  }
  .shell,
  .back-to-app {
    pointer-events: auto;
  }
  .shell {
    position: relative;
    z-index: 31;
    background: var(--bg);
    transform-origin: left center;
    transition:
      transform var(--settings-t) var(--settings-ease),
      filter var(--settings-t) var(--settings-ease),
      border-radius var(--settings-t) var(--settings-ease),
      box-shadow var(--settings-t) var(--settings-ease);
  }
  .shell.away {
    transform: translateX(calc(var(--settings-w) + 24px)) rotateY(-15deg) scale(0.9);
    /* за панелью настроек окно чуть матовеет — как стекло в душе: темнее и самую малость размыто */
    filter: brightness(0.42) blur(1.6px) saturate(0.85);
    border-radius: 18px;
    box-shadow: -30px 0 80px rgba(0, 0, 0, 0.6);
  }
  .back-to-app {
    position: absolute;
    inset: 0 0 0 var(--settings-w);
    z-index: 32;
    cursor: pointer;
  }
  /* панель вкладок справа — всё зеркально: окно уезжает влево, правый край уходит вглубь */
  :global(:root.side-right) .stage {
    perspective-origin: 70% 50%;
  }
  :global(:root.side-right) .shell {
    transform-origin: right center;
  }
  :global(:root.side-right) .shell.away {
    transform: translateX(calc(-1 * (var(--settings-w) + 24px))) rotateY(15deg) scale(0.9);
    box-shadow: 30px 0 80px rgba(0, 0, 0, 0.6);
  }
  :global(:root.side-right) .back-to-app {
    inset: 0 var(--settings-w) 0 0;
  }
  @media (prefers-reduced-motion: reduce) {
    .shell {
      transition: filter 0.2s linear;
    }
  }
  .shell {
    display: grid;
    grid-template-columns: var(--rail-w) minmax(0, 1fr);
    grid-template-rows: minmax(0, 1fr) auto;
    height: 100vh;
    padding: 0 var(--gap) var(--gap) 0;
    gap: var(--gap);
  }
  :global(.rail) {
    grid-row: 1 / span 2;
  }
  .card {
    display: flex;
    flex-direction: column;
    min-height: 0;
    margin-top: var(--gap);
    border-radius: var(--radius-xl);
    /* тема под обложку: сверху — оттенок обложки, ниже — обычная поверхность */
    background: linear-gradient(180deg, color-mix(in srgb, var(--tint) 70%, var(--surface-0)) 0, var(--surface-0) 420px);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    overflow: hidden;
  }
  .top {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 50px;
    padding: 8px 6px 2px 28px;
  }
  .spacer {
    flex: 1;
    align-self: stretch;
  }
  .card {
    position: relative;
  }
  /* островок — в вырезе карточки: 4 px вокруг кнопок, фон окна (top/right +4 к карточке) */
  .island {
    position: absolute;
    top: var(--gap);
    right: var(--gap);
    z-index: 4;
    padding: 4px;
  }
  /* полоса прокрутки не уходит под чёлку */
  .scroll::-webkit-scrollbar-track {
    margin-top: var(--notch-h, 0px);
  }
  .own-head .top {
    position: absolute;
    top: 0;
    right: 0;
    z-index: 3;
    min-height: 0;
    padding: 6px 6px 0 0;
  }
  /* тонкая полоса сверху — за неё окно по-прежнему можно тащить */
  .drag-strip {
    position: absolute;
    inset: 0 0 auto 0;
    height: 12px;
    z-index: 2;
  }
  .own-head .top .spacer {
    display: none;
  }
  .own-head .page {
    padding-top: 14px;
  }
  .fixed-page .scroll {
    display: flex;
    flex-direction: column;
    overflow: hidden;
  }
  .fixed-page .page {
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;
    padding-bottom: 0;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    overflow-x: hidden;
    transition: margin-right var(--normal) var(--ease);
  }
  /* правая панель «Очередь / Текст»: страница ужимается, панель лежит справа внутри карточки */
  .scroll.with-pane {
    margin-right: calc(var(--pane-w) + 8px);
  }
  .card {
    --pane-w: min(400px, 44%);
  }
  .pane-slot {
    position: absolute;
    top: calc(var(--notch-h, 44px) + 8px);
    right: 8px;
    bottom: 8px;
    z-index: 3;
    display: flex;
    flex-direction: column;
    width: var(--pane-w);
  }
  .pane-slot > :global(.pane) {
    flex: 1;
  }
  .page {
    position: relative;
    z-index: 0;
    padding: 12px 28px 32px;
    animation: page-in var(--normal) var(--ease);
  }
  @keyframes page-in {
    from {
      opacity: 0;
      transform: translateY(6px);
    }
  }
  /* нижний плеер — над карточкой страницы: его всплывашки (эквалайзер, скорость) выше всего */
  .player-slot {
    position: relative;
    z-index: 6;
  }
  /* без плеера снизу — карточка занимает всю высоту */
  .shell.solo {
    grid-template-rows: minmax(0, 1fr) 0;
    row-gap: 0;
  }
  /* отступ над плеером тает вместе с ним, а не прыгает; ширина панели (раскрытие полки Sonar) — плавно,
     --rail-w зарегистрирован в app.css */
  .shell {
    transition-property: transform, filter, border-radius, box-shadow, row-gap, --rail-w;
    transition-duration: var(--settings-t), var(--settings-t), var(--settings-t), var(--settings-t), 0.28s, 0.34s;
  }
  @media (prefers-reduced-motion: reduce) {
    .shell {
      transition-property: filter;
      transition-duration: 0.2s;
    }
  }

  /* ---- позиция мини-плеера (Плеер → Мини плеер, mini.position) ---- */
  /* сверху: плеер над карточкой, кнопки окна остаются справа — плеер им уступает место */
  .shell.mini-top {
    grid-template-rows: auto minmax(0, 1fr);
  }
  .shell.mini-top.solo {
    grid-template-rows: 0 minmax(0, 1fr);
  }
  .mini-top .player-slot {
    grid-row: 1;
    margin-top: var(--gap);
    /* уступает островку кнопок окна (в «Чёлке» там ещё настройки и аватар) — по его настоящей ширине */
    margin-right: calc(var(--island-w, 144px) + var(--gap));
  }
  .mini-top .card {
    grid-row: 2;
    margin-top: 0;
  }
  .shell.tabs-top.mini-top {
    grid-template-rows: var(--rail-w) auto minmax(0, 1fr);
  }
  .tabs-top.mini-top .player-slot {
    grid-row: 2;
    margin-right: 0;
  }
  .tabs-top.mini-top .card {
    grid-row: 3;
  }
  .shell.tabs-bottom.mini-top {
    grid-template-rows: auto minmax(0, 1fr) var(--rail-w);
  }
  .tabs-bottom.mini-top .card {
    grid-row: 2;
  }
  /* плавающий: карточка на всю высоту, плеер парит над её низом */
  .shell.mini-floating {
    grid-template-rows: minmax(0, 1fr) 0;
    row-gap: 0;
  }
  .shell.tabs-top.mini-floating {
    grid-template-rows: var(--rail-w) minmax(0, 1fr) 0;
  }
  .shell.tabs-bottom.mini-floating {
    grid-template-rows: minmax(0, 1fr) 0 var(--rail-w);
  }
  /* под парящим плеером страница не прячет низ */
  .mini-floating .page {
    padding-bottom: calc(var(--player-h) + 48px);
  }
  /* снизу во всю ширину: боковая панель кончается над плеером, плеер — от края до края окна */
  .shell.mini-bottom_full:not(.tabs-top, .tabs-bottom) :global(.rail) {
    grid-row: 1;
  }
  .shell.mini-bottom_full:not(.tabs-top, .tabs-bottom) .player-slot {
    grid-column: 1 / -1;
    margin-left: var(--gap);
  }
  .shell.tabs-right.mini-bottom_full .player-slot {
    margin: 0 var(--gap) 0 0;
  }
  .mini-floating .player-slot {
    position: fixed;
    z-index: 20;
    width: min(760px, calc(100vw - 120px));
    cursor: grab;
    filter: drop-shadow(0 18px 36px oklch(0 0 0 / 0.5));
  }
  .mini-floating .player-slot:global(.dragging) {
    cursor: grabbing;
  }

  /* плавающая панель вкладок (tabs.style = floating) — вне сетки, колонка под неё нулевая */
  .shell.tstyle-floating {
    grid-template-columns: 0 minmax(0, 1fr);
  }
  .tstyle-floating .card,
  .tstyle-floating .player-slot {
    grid-column: 2;
  }

  /* ---- «Чёлка» (tabs.style = notch, COMMUNITY Э2): колонки нет, разделы — в выемке по центру карточки ---- */
  .shell.tstyle-notch {
    --rail-w: 0px;
    grid-template-columns: 0 minmax(0, 1fr);
  }
  .tstyle-notch .card,
  .tstyle-notch .player-slot {
    grid-column: 2;
  }
  /* выемка над карточкой: по центру окна (карточка симметрична — по зазору слева и справа) */
  .notch-slot {
    position: absolute;
    top: var(--gap);
    left: 50%;
    z-index: 5;
    translate: -50% 0;
    transition: top 0.28s var(--ease);
  }
  .shell.mini-top:not(.solo) .notch-slot {
    top: calc(2 * var(--gap) + var(--mini-h, 0px));
  }
  .island.with-corner {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }
  /* верхняя полоса карточки высотой с выемку: знак слева, пустое место — перетаскивание окна */
  .band {
    flex: none;
    display: flex;
    align-items: center;
    height: max(var(--center-notch-h, 48px), var(--notch-h, 0px));
    padding: 0 var(--sp-4);
  }
  .band-logo {
    display: grid;
    place-items: center;
    width: var(--ctl-m);
    height: var(--ctl-m);
    border-radius: 999px;
  }
  .band-logo:hover {
    background: var(--hover);
  }
  /* правая панель «Очередь / Текст» — под полосой */
  .notched .pane-slot {
    top: calc(max(var(--center-notch-h, 48px), var(--notch-h, 0px)) + var(--sp-2));
  }
  /* «Подстраивать вкладки» в «Чёлке» красить нечего: выемка — дыра в карточке, сквозь неё виден фон окна (подкрашенный
     прямоугольник не лёг бы в обратные скругления). Скрытие элементов выемку тоже не гасит — пустая дыра выглядела бы
     поломкой (решение 2026-12-01). */
  .notched .scroll::-webkit-scrollbar-track {
    margin-top: 0;
  }

  /* ---- «Вкладки в заголовке» (tabs.style = titlebar): полоса над карточкой — та же раскладка, что «сверху» ---- */
  .shell.tstyle-titlebar {
    --rail-w: calc(var(--ctl-l) + var(--sp-1) + var(--gap));
  }
  :global(:root.tabs-adapt) .shell.tstyle-titlebar :global(.titlebar) {
    border-radius: var(--radius-l);
    background: color-mix(in oklch, var(--tint) 45%, transparent);
  }
  /* скрытие элементов: гаснут разделы и поиск, знак и кнопки окна остаются (иначе окно не закрыть, пока мышь стоит) */
  :global(:root.tabs-autohide.ui-still) .shell.tstyle-titlebar :global(.titlebar:not(:hover, :focus-within) :is(.tabs, .mid)) {
    opacity: 0;
  }
  .shell.tstyle-titlebar :global(.titlebar :is(.tabs, .mid)) {
    transition: opacity 0.4s var(--ease);
  }
  .shell.tstyle-titlebar :global(.titlebar) {
    transition: background 0.4s var(--ease);
  }

  /* ---- позиция вкладок (Интерфейс → Вкладки, tabs.position) ---- */
  /* справа: зеркально — карточка и плеер слева, панель справа на всю высоту */
  .shell.tabs-right {
    grid-template-columns: minmax(0, 1fr) var(--rail-w);
    padding: 0 0 var(--gap) var(--gap);
  }
  .tabs-right :global(.rail) {
    grid-column: 2;
    grid-row: 1 / span 2;
  }
  .tabs-right .card,
  .tabs-right .player-slot {
    grid-column: 1;
    grid-row: auto;
  }
  .tabs-right .card {
    grid-row: 1;
  }
  .tabs-right .player-slot {
    grid-row: 2;
  }
  .tabs-right .island {
    right: calc(var(--rail-w) + var(--gap));
  }
  /* сверху / снизу: панель — горизонтальная полоса во всю ширину */
  .shell.tabs-top,
  .shell.tabs-bottom {
    grid-template-columns: minmax(0, 1fr);
    padding: 0 var(--gap) var(--gap);
  }
  .shell.tabs-top {
    grid-template-rows: var(--rail-w) minmax(0, 1fr) auto;
  }
  .shell.tabs-top.solo {
    grid-template-rows: var(--rail-w) minmax(0, 1fr) 0;
  }
  .tabs-top :global(.rail) {
    grid-row: 1;
    grid-column: 1;
  }
  .top-drag {
    grid-row: 1;
    grid-column: 1;
    margin-top: var(--gap);
  }
  .tabs-top .card {
    grid-row: 2;
    grid-column: 1;
  }
  .tabs-top .player-slot {
    grid-row: 3;
  }
  .tabs-top .island {
    top: calc(var(--gap) + (var(--rail-w) - var(--gap) - 40px) / 2);
    right: calc(var(--gap) + 8px);
  }
  .shell.tabs-bottom {
    grid-template-rows: minmax(0, 1fr) auto var(--rail-w);
  }
  .shell.tabs-bottom.solo {
    grid-template-rows: minmax(0, 1fr) 0 var(--rail-w);
  }
  .tabs-bottom :global(.rail) {
    grid-row: 3;
    grid-column: 1;
  }
  .tabs-bottom .card {
    grid-row: 1;
    grid-column: 1;
  }
  .tabs-bottom .player-slot {
    grid-row: 2;
  }
  /* Скрытие элементов (tabs.autohide): мышь замерла — панель и мини-плеер гаснут, а карточка страницы
     плавно занимает их место, чтобы не оставалось пустых полей (владелец 2026-11-22). Отрицательные
     поля, а не сетка: длины анимируются, а «auto» у строки мини-плеера — нет. Плавающие панель и
     мини-плеер места в сетке не занимают — для них ничего не надо. */
  .card {
    transition:
      margin 0.45s var(--ease),
      border-radius 0.45s var(--ease);
  }
  /* панель (не плавающая): слева / справа — по ширине панели (она прижата к краю окна, зазор остаётся) */
  :global(:root.tabs-autohide.ui-still) .shell.tabs-left:not(.tstyle-floating) .card {
    margin-left: calc(-1 * var(--rail-w));
  }
  :global(:root.tabs-autohide.ui-still) .shell.tabs-right:not(.tstyle-floating) .card {
    margin-right: calc(-1 * var(--rail-w));
  }
  /* сверху: полоса вкладок (и мини-плеер под ней, если он сверху); обычный отступ сверху — var(--gap) */
  :global(:root.tabs-autohide.ui-still) .shell.tabs-top:not(.tstyle-floating, .tstyle-titlebar) .card {
    margin-top: calc(var(--gap) - var(--rail-w));
  }
  /* с мини-плеером в сетке между полосой и карточкой ещё зазор строк */
  :global(:root.tabs-autohide.ui-still) .shell.tabs-top:not(.tstyle-floating, .tstyle-titlebar, .solo) .card {
    margin-top: calc(-1 * var(--rail-w));
  }
  :global(:root.tabs-autohide.ui-still) .shell:not(.tabs-top, .solo).mini-top .card,
  :global(:root.tabs-autohide.ui-still) .shell.tabs-top.tstyle-floating:not(.solo).mini-top .card {
    margin-top: calc(-1 * var(--mini-h, 0px));
  }
  :global(:root.tabs-autohide.ui-still) .shell.tabs-top:not(.tstyle-floating, .tstyle-titlebar, .solo).mini-top .card {
    margin-top: calc(-1 * (var(--rail-w) + var(--mini-h, 0px) + var(--gap)));
  }
  /* «Вкладки в заголовке»: полоса с кнопками окна остаётся на месте (гаснут только разделы и поиск) — карточка
     закрывает лишь мини-плеер сверху */
  :global(:root.tabs-autohide.ui-still) .shell.tstyle-titlebar:not(.solo).mini-top .card {
    margin-top: calc(-1 * (var(--mini-h, 0px) + var(--gap)));
  }
  /* «Чёлка» + мини-плеер сверху: карточка поднялась на место плеера — выемка за ней */
  :global(:root.tabs-autohide.ui-still) .shell.tstyle-notch.mini-top:not(.solo) .notch-slot {
    top: calc(2 * var(--gap));
  }
  /* снизу: мини-плеер, полоса вкладок или оба — каждый со своим зазором */
  :global(:root.tabs-autohide.ui-still) .shell:not(.solo):is(.mini-bottom, .mini-bottom_full) .card {
    margin-bottom: calc(-1 * (var(--mini-h, 0px) + var(--gap)));
  }
  :global(:root.tabs-autohide.ui-still) .shell.tabs-bottom:not(.tstyle-floating) .card {
    margin-bottom: calc(-1 * (var(--rail-w) + var(--gap)));
  }
  :global(:root.tabs-autohide.ui-still) .shell.tabs-bottom.solo:not(.tstyle-floating) .card {
    margin-bottom: calc(-1 * var(--rail-w));
  }
  :global(:root.tabs-autohide.ui-still) .shell.tabs-bottom:not(.tstyle-floating, .solo):is(.mini-bottom, .mini-bottom_full) .card {
    margin-bottom: calc(-1 * (var(--rail-w) + var(--mini-h, 0px) + 2 * var(--gap)));
  }
  /* карточка поверх погасших панели и мини-плеера */
  :global(:root.tabs-autohide.ui-still) .card {
    z-index: 1;
  }
  @media (prefers-reduced-motion: reduce) {
    .card {
      transition: none;
    }
  }
</style>
