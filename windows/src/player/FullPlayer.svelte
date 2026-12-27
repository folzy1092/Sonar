<script lang="ts">
  import SidePane from '../app/SidePane.svelte'
  import { hasLayer } from '../lib/focus-layer'
  import { CoverGesture } from './cover-gesture'
  import { repeatIcon, repeatLabel, shuffleLabel } from './repeat-ui'
  import { onMount, tick } from 'svelte'
  import { fullscreenIdle } from './full-player-idle'
  import { cubicOut } from 'svelte/easing'
  import { fade } from 'svelte/transition'
  import Icon from '../components/Icon.svelte'
  import PlayPause from '../components/PlayPause.svelte'
  import { pulse } from '../lib/pulse'
  import { replay } from '../lib/replay'
  import { fitTitle, FULL_LINES, COMPACT_LINES } from '../lib/fit-title'
  import { settings } from '../lib/settings.svelte'
  import IconButton from '../components/IconButton.svelte'
  import Cover from '../components/Cover.svelte'
  import WindowControls from '../app/WindowControls.svelte'
  import Volume from './Volume.svelte'
  import SeekBar from './SeekBar.svelte'
  import Wave from './Wave.svelte'
  import WhyLine from './WhyLine.svelte'
  import FixedTempoBadge from './FixedTempoBadge.svelte'
  import BlendButton from './BlendButton.svelte'
  import SpeedButton from './SpeedButton.svelte'
  import OwnSoundChip from './OwnSoundChip.svelte'
  import ArtBackdrop from './ArtBackdrop.svelte'
  import LyricsView from '../lyrics/LyricsView.svelte'
  import LyricsMenu from '../lyrics/LyricsMenu.svelte'
  import LyricCardDialog from '../lyrics/LyricCardDialog.svelte'
  import type { Track } from '../lib/api'
  import { lyricPick } from '../lyrics/lyric-pick.svelte'
  import { LYRIC_MAX_LINES } from '../lib/lyric-card-layout'
  import { pop, reducedMotion } from '../lib/motion'
  import { lyrics, type LyricsViewMode } from '../lyrics/lyrics.svelte'
  import { player, formatTime } from './player.svelte'
  import { sleep } from './sleep.svelte'
  import { library } from '../lib/library.svelte'
  import { hasSelection } from '../lib/selection'
  import { openRef } from '../app/router.svelte'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { downloads } from '../lib/downloads.svelte'
  import { trackMenu } from '../lib/menu.svelte'
  import { isLocalRef } from '../lib/services'
  import { reupload } from '../lib/reupload.svelte'
  import { screenGroup, trackGroup, transport, type ControlButton } from './controls-layout'

  import LocalVideoBackdrop from '../components/LocalVideoBackdrop.svelte'
  import ClipStage from '../components/ClipStage.svelte'
  import ClipLines from './ClipLines.svelte'
  import ClipSeek from './ClipSeek.svelte'
  import ClipMenu from './ClipMenu.svelte'
  import { clips, clipTrack, useClipScreen } from '../lib/clips/session.svelte'
  import { clipLayout } from './clip-layout'

  let mediaRate = $state(1)
  $effect(() => {
    const media = player.media
    const updateRate = () => { mediaRate = media?.playbackRate ?? 1 }
    updateRate()
    media?.addEventListener('ratechange', updateRate)
    return () => media?.removeEventListener('ratechange', updateRate)
  })
  const track = $derived(player.current)
  /** Перезалив — настоящий артист и чистое название (`lib/reupload.svelte.ts`). */
  const shown = $derived(reupload.of(track))
  const title = $derived(shown?.title ?? track?.title ?? '')
  const liked = $derived(library.isLiked(track?.ref))
  const avatar = $derived(settings.get('player.artist_avatars') ? (track?.artists[0]?.avatar_url ?? null) : null)
  let clipView = $state<LyricsViewMode | null>(null)
  let queueOpen = $state(false)
  let queuePane = $state<SidePane>()
  function backQueue() {
    if (!queuePane?.back()) void setQueue(false)
  }
  const withCover = $derived(queueOpen || lyrics.coverShown)
  async function setQueue(on: boolean) {
    closeMenu()
    idle.input()
    queueOpen = on
    await tick()
    if (!hasLayer() && on === queueOpen)
      root?.querySelector<HTMLElement>(on ? '[data-queue-scroll]' : '.show-queue')?.focus({preventScroll:true})
  }
  /** Режим «Клипы» (docs/WINDOWS_CLIP_LYRICS_UI.md): своя раскладка — крупный кадр сверху, под ним строки песни,
   *  название, ползунок и та же нижняя панель. Вид текста (`lyrics.view`) не трогаем: выход возвращает прежний вид. */
  useClipScreen(() => clipTrack(track, shown))
  const clipsOff = $derived(clips.unavailable)
  const clipStaged = $derived(!clipsOff && clips.staged)
  // Временный режим не меняет выбранную раскладку текста и обложки.
  let largeArt = $state(false)
  const quiet = $derived(largeArt && !!track && !clipStaged)
  $effect(() => {
    if (clipStaged || !track) largeArt = false
    if (clipStaged || !track || lyricPick.on) queueOpen = false
  })
  async function setLargeArt(on: boolean) {
    closeMenu()
    idle.input()
    largeArt = on
    await tick()
    root?.querySelector<HTMLButtonElement>(on ? '.quiet-player button.play' : '.large-cover')?.focus({preventScroll:true})
  }
  const hasLyrics = $derived(lyrics.hasText)
  // В клипе по умолчанию показываем текст под кадром, если пользователь не отключил его в настройках вида.
  // Явный выбор внутри клипа не меняет обычный плеер.
  const effectiveView = $derived(clipStaged ? clipView ?? (lyrics.view === 'cover' ? 'cover' : 'both') : lyrics.view)
  const withText = $derived(clipStaged ? effectiveView !== 'cover' && hasLyrics : lyrics.shown)
  $effect(() => {
    // idle означает, в частности, что окно временно скрыто. Это не выход из клипа.
    if (!clipStaged && clips.view.kind !== 'idle') clipView = null
  })
  function changeView(next: LyricsViewMode) {
    queueOpen = false
    if (clipStaged) clipView = next
    else lyrics.setView(next)
  }
  const withCol = $derived(withCover)
  /** «Обложка и текст» — строки под кадром; «только текст» — кадр слева, весь текст справа; «только обложка» — без слов. */
  const clipSide = $derived(clipStaged && withText && effectiveView === 'lyrics')
  const clipWords = $derived(clipStaged && withText && !clipSide)
  /** Видео — источник: нижние «играть/пауза», время и перемотка управляют им. */
  const driving = $derived(!clipsOff && clips.driving)
  const clipVideo = $derived(clips.view.kind === 'video' && clips.view.ref === track?.ref ? clips.view : null)
  // IFrame API не выдаёт кадры. Во время поиска и показа клипа оставляем неподвижную обложку.
  // У трека без картинки по-прежнему доступен постер выбранного видео.
  const clipBackdrop = $derived(track?.cover_url ||
    (clipVideo && !offline.on ? `https://i.ytimg.com/vi/${clipVideo.video.id}/hqdefault.jpg` : null))
  let clipMenu = $state<HTMLElement | null>(null)
  /** Кнопка видео: при показанном клипе — меню видео, иначе — включить или выключить режим. */
  // Нижняя кнопка относится к тому же источнику, что и таймлайн. Выбор клипа — отдельное действие.
  function pressPlay() { void player.command('toggle') }
  const clipMenuOn = $derived(!clipsOff && (clips.view.kind === 'video' || clips.view.kind === 'failed'))
  function videoButton(e: MouseEvent & { currentTarget: HTMLButtonElement }) {
    if (clipsOff) return
    if (clipMenu) { clipMenu = null; return }
    if (clipMenuOn) clipMenu = e.currentTarget
    else clips.ctl.toggle()
  }
  function closeClipMenu(restoreFocus: boolean) {
    const opener = clipMenu
    clipMenu = null
    if (restoreFocus && opener?.isConnected) opener.focus({ preventScroll: true })
  }
  $effect(() => { if (!clipMenuOn) clipMenu = null })

  // размеры кадра — по измеренному содержимому (player/clip-layout.ts)
  let winW = $state(innerWidth)
  let winH = $state(innerHeight)
  let footerH = $state(78)
  let notch = $state({ w: 150, h: 36 })
  let seekH = $state(18)
  let fsScale = $state(1)
  $effect(() => {
    void winW
    void winH
    if (!root) return
    fsScale = parseFloat(getComputedStyle(root).getPropertyValue('--fs')) || 1
    const sides = [...root.querySelectorAll<HTMLElement>(':scope > header .notch')]
    if (sides.length) notch = { w: Math.max(...sides.map((n) => n.offsetWidth)), h: Math.max(...sides.map((n) => n.offsetHeight)) }
  })
  // подпись считается по шрифтам, а не замером: замер зависит от выбранного уровня и качал бы раскладку.
  // Полная: название 20 px × 1,2, зазор 2, артисты 14 px × 1,3 (не ниже аватарки 16); сжатая — одна строка
  // не ниже пилюль источника (24)
  const clipMeta = $derived({
    full: Math.ceil(20 * 1.2 * fsScale) + 2 + Math.max(16, Math.ceil(14 * 1.3 * fsScale)),
    compact: Math.max(24, Math.ceil(17 * 1.2 * fsScale), Math.ceil(14 * 1.3 * fsScale)),
  })
  let away = $state(false)
  const clipBox = $derived(clipLayout({
    width: winW,
    height: winH,
    footer: footerH,
    notchW: notch.w,
    notchH: notch.h,
    // ClipLines: текущая строка 22 px × 1,3 (умножается на размер текста интерфейса)
    lineCurrent: clipWords ? Math.ceil(22 * 1.3 * fsScale) : 0,
    lineNext: clipWords ? Math.ceil(22 * 0.78 * 1.3 * fsScale) : 0,
    metaFull: clipMeta.full,
    metaCompact: clipMeta.compact,
    seek: seekH,
    side: clipSide,
  }))
  function clipPhaseText(phase: string): string {
    if (clips.buffering && (phase === 'cued' || phase === 'playing')) return clips.bufferedPercent === null
      ? t('Буферизация видео…') : t('Буфер видео: {n}%', { n: clips.bufferedPercent })
    switch (phase) {
      case 'loading': return t('Подключаю плеер YouTube…')
      case 'held': return t('Жду конца перехода')
      case 'yielded': return t('Играет Sonar — видео на паузе')
      case 'cued': return t('Смотреть в Sonar')
      case 'starting': return t('Подключаю плеер YouTube…')
      case 'blocked': return t('Нажми ▶ в кадре, чтобы запустить клип')
      default: return ''
    }
  }
  const dl = $derived(track && !isLocalRef(track.ref) ? downloads.stateOf(track.ref) : 'unsupported')
  const dlBusy = $derived(dl === 'queued' || dl === 'active')
  /** Подпись состояния скачивания на «⋯»: пусто, пока трек не качался (и у своих файлов). */
  const dlNote = $derived(
    dl === 'queued' ? t('В очереди на скачивание') : dl === 'active' ? t('Скачивается') : dl === 'done' ? t('Скачано') : dl === 'failed' ? t('Не скачалось') : '',
  )
  const moreTitle = $derived(dlNote ? `${t('Меню трека')} · ${dlNote}` : t('Меню трека'))

  let menuAt = $state<{ x: number; y: number } | 'button' | null>(null)
  let menuTrigger = $state<HTMLElement | null>(null)
  let root = $state<HTMLDivElement>()

  function closeMenu(restoreFocus = false) {
    menuAt = null
    if (restoreFocus && menuTrigger?.isConnected) menuTrigger.focus({preventScroll:true})
    menuTrigger = null
  }

  function showMenuButton(e: MouseEvent & {currentTarget: HTMLButtonElement}) {
    if (menuAt) { closeMenu(); return }
    menuTrigger = e.currentTarget
    menuAt = 'button'
  }

  /** Кнопка скорости в углу — плашка «Свой звук» открывает её всплывашку. */
  let speed: SpeedButton | undefined = $state()

  function openArtist(ref: string) {
    if (hasSelection()) return
    lyrics.close()
    openRef(ref)
  }


  function openMenu(e: MouseEvent) {
    if (e.defaultPrevented) return
    e.preventDefault()
    if (!track || ignoreClick || quiet) return
    const active = document.activeElement
    menuTrigger = active instanceof HTMLElement && root?.contains(active) && !active.closest('[inert]') ? active : root ?? null
    menuAt = { x: e.clientX, y: e.clientY }
  }

  // меню закрыли без выбора — строка под правым кликом больше не подсказка для «Выбрать строки»
  $effect(() => {
    if (!menuAt) lyricPick.hint = null
  })

  /** Карточка со строками (PACK_2 §5): выбранные строки текста, пока открыто окно превью. */
  let card = $state<{ lines: string[]; track: Track } | null>(null)
  // другой текст (сменился трек) — выбор и карточка прошлого трека не нужны
  $effect(() => {
    void lyrics.data
    lyricPick.cancel()
    card = null
  })
  // выбор начали, когда видна только обложка, — показать текст рядом
  $effect(() => {
    if (lyricPick.on && !clipStaged && !withText && hasLyrics) changeView('both')
  })
  // в режиме клипа строки для карточки выбирают в колонке всего текста («Только текст»): в двухстрочном виде нечего отмечать
  $effect(() => {
    if (lyricPick.on && clipStaged && hasLyrics && effectiveView !== 'lyrics') changeView('lyrics')
  })
  function makeCard() {
    const all = lyrics.data?.lines ?? []
    const picked = lyricPick.picked.map((i) => all[i]?.text ?? '').filter(Boolean)
    if (!picked.length || !track) return
    // трек — копией: смена трека не должна подменить название и обложку уже выбранных строк
    card = { lines: picked, track: { ...track } }
    lyricPick.cancel()
  }

  /** Появление: лёгкое приближение + проявление. */
  function zoom(_node: Element, { duration = 280 } = {}) {
    if (reducedMotion()) return { duration: 0 }
    return {
      duration,
      easing: cubicOut,
      css: (t: number) => `opacity: ${t}; transform: scale(${1.03 - 0.03 * t})`,
    }
  }

  onMount(() => {
    if (!hasLayer()) root?.focus({preventScroll:true})
    const key = (e: KeyboardEvent) => {
      if (e.key !== 'Escape' || e.defaultPrevented || hasLayer() || menuAt || card || otherPopover || trackMenu.target || clipMenu) return
      if (quiet) void setLargeArt(false)
      else if (queueOpen) backQueue()
      else if (lyricPick.on) lyricPick.cancel()
      else lyrics.close()
    }
    window.addEventListener('keydown', key)
    return () => {
      window.removeEventListener('keydown', key)
      lyricPick.cancel()
    }
  })

  // трек кончился и очереди нет — закрыть нечего показывать
  $effect(() => {
    if (!track) lyrics.close()
  })

  let selected = $state(false)
  let pointerHeld = $state(false)
  let keyboardFocus = $state(false)
  let otherPopover = $state(false)
  let scrubbing = $state(false)
  const upcoming = $derived(!sleep.endOfTrack && !driving ? player.nextTrackPreview : null)
  const blendCue = $derived.by(() => {
    const { phase, next } = player.blend
    if (!next || !track || !upcoming || scrubbing || (phase !== 'planned' && phase !== 'prerolling')) return null
    if (next.from.ref !== track.ref || next.to.ref !== upcoming.ref) return null
    const cue = next.plan.outMs
    return cue > player.positionMs && cue < (player.durationMs || track.duration_ms) ? formatTime(cue) : null
  })
  let ignoreClick = false
  let lastPosition: [number, number] | null = null
  let timelineNode = $state<HTMLDivElement>()
  let timelineReady = $state(true)
  // Скрытие управления не меняет размеры кадра. До первого видимого кадра входа ползунок недоступен.
  const idle = fullscreenIdle(hidden => {
    if (away === hidden) return
    timelineReady = !hidden && reducedMotion()
    away = hidden
  })
  $effect(() => {
    const node = timelineNode
    if (!node || away || timelineReady) return
    let frame = 0
    const reveal = () => {
      if (away || node !== timelineNode) return
      const visible = Number(getComputedStyle(node).opacity) > 0
      // При быстром возврате после начала скрытия непрозрачность уже может быть ненулевой.
      // Все равно дождаться конца задержки именно нового CSS-перехода.
      const delayed = node.getAnimations().some(animation =>
        'transitionProperty' in animation && animation.transitionProperty === 'opacity' &&
        (typeof animation.currentTime !== 'number' || animation.currentTime < (animation.effect?.getTiming().delay ?? 0)))
      if (visible && !delayed) timelineReady = true
      else frame = requestAnimationFrame(reveal)
    }
    frame = requestAnimationFrame(reveal)
    return () => cancelAnimationFrame(frame)
  })

  $effect(() => {
    idle.allow(!quiet && !queueOpen && (player.playing || (driving && clips.videoPlaying)) && !player.loading && !menuAt && !card && !trackMenu.target &&
      !lyricPick.on && !selected && !pointerHeld && !keyboardFocus && !otherPopover && !scrubbing && !clipMenu)
  })

  onMount(() => {
    const node = root
    const focused = () => {
      const current = document.activeElement
      keyboardFocus = current instanceof HTMLElement && !!node?.contains(current) &&
        !!current.closest('.fullscreen-control') && current.matches(':focus-visible')
    }
    const selection = () => {
      const sel = window.getSelection()
      selected = !!(sel && !sel.isCollapsed && node?.contains(sel.anchorNode))
    }
    const popover = () => { otherPopover = !!node?.querySelector('.speed-slot [aria-expanded="true"]') }
    const changed = new MutationObserver(popover)
    if (node) changed.observe(node, {subtree:true, childList:true, attributes:true, attributeFilter:['aria-expanded']})
    const afterFocus = () => queueMicrotask(focused)
    const release = () => { swipe.cancel(); pointerHeld = false; scrubbing = false }
    const key = (e: KeyboardEvent) => {
      if (hasLayer()) return
      const wasHidden = away
      idle.input()
      afterFocus()
      if (wasHidden && e.key === 'Tab') {
        e.preventDefault()
        void tick().then(() => {
          const targets = node?.querySelectorAll<HTMLButtonElement>('.fullscreen-control button:not(:disabled)')
          if (targets?.length) targets[e.shiftKey ? targets.length - 1 : 0].focus()
        })
      }
    }

    document.addEventListener('focusin',afterFocus)
    document.addEventListener('focusout',afterFocus)
    document.addEventListener('selectionchange',selection)
    window.addEventListener('keydown',key,true)
    window.addEventListener('pointerup',finishSwipe,true)
    window.addEventListener('pointerup',release,true)
    window.addEventListener('pointercancel',release,true)
    window.addEventListener('blur',release)
    return () => {
      idle.stop()
      changed.disconnect()
      document.removeEventListener('focusin',afterFocus)
      document.removeEventListener('focusout',afterFocus)
      document.removeEventListener('selectionchange',selection)
      window.removeEventListener('keydown',key,true)
      window.removeEventListener('pointerup',finishSwipe,true)
      window.removeEventListener('pointerup',release,true)
      window.removeEventListener('pointercancel',release,true)
      window.removeEventListener('blur',release)
    }
  })

  const swipe = new CoverGesture()
  $effect(() => {
    void track
    swipe.cancel()
  })

  function finishSwipe(e: PointerEvent) {
    const action = swipe.end(e)
    if (!action || !track || clipCovered || clipStaged || quiet || lyricPick.on || hasLayer()) return
    if (action === 'next') void player.command('next')
    if (action === 'previous') void player.command('prev')
    if (action === 'queue') void setQueue(true)
    if (action === 'back') {
      if (queueOpen) backQueue()
      else lyrics.close()
    }
  }

  function move(e: PointerEvent) {
    swipe.move(e)
    if (lastPosition?.[0] === e.clientX && lastPosition[1] === e.clientY) return
    lastPosition = [e.clientX, e.clientY]
    idle.input()
  }

  function pointerDown(e: PointerEvent) {
    swipe.cancel()
    const art = e.target instanceof Element ? e.target.closest<HTMLElement>('.col > .art') : null
    if (art && !away && !clipCovered && !hasLayer()) swipe.begin(e, art.offsetWidth)
    ignoreClick = away
    pointerHeld = true
    if (ignoreClick) {
      e.preventDefault()
      e.stopPropagation()
    }
    idle.input()
  }

  /** Кадр клипа закрыт меню или карточкой: видео на паузе и спрятано (на iframe ничего не кладём). */
  const clipCovered = $derived(!!menuAt || !!card || !!trackMenu.target || otherPopover || !!clipMenu)

  function revealClick(e: MouseEvent) {
    if (!ignoreClick) return
    ignoreClick = false
    e.preventDefault()
    e.stopPropagation()
  }
</script>

{#snippet upcomingLine()}
  {#if upcoming && !scrubbing}
    <div class="upcoming" title={upcoming.title + ' · ' + upcoming.artist}>
      <span>{blendCue ? t('Blend в {time}', { time: blendCue }) : t('Далее')}</span>
      <span class="song">{upcoming.title} · {upcoming.artist}</span>
    </div>
  {/if}
{/snippet}

<svelte:window bind:innerWidth={winW} bind:innerHeight={winH} />

<div class="fs" style:--controls-height={footerH + 'px'} data-fx-overlay class:away class:clipmode={clipStaged} bind:this={root} onpointermove={move} onpointerdowncapture={pointerDown}
  onclickcapture={revealClick} transition:zoom role="dialog" aria-label={t('Полноэкранный плеер')} tabindex="-1" oncontextmenu={openMenu}>
  {#if !clipStaged}
    <ArtBackdrop />
  {:else if clipBackdrop}
    {#key offline.src(clipBackdrop)}
      <img class="clip-poster" src={offline.src(clipBackdrop)} alt="" aria-hidden="true" referrerpolicy="no-referrer"
        onload={e => e.currentTarget.classList.add('loaded')} onerror={e => { e.currentTarget.setAttribute('hidden', '') }} />
    {/key}
  {/if}
  {#if track && !clips.remotelyDisabled}
    <LocalVideoBackdrop trackRef={track.ref} positionMs={player.positionMs}
      playing={player.playing && !player.loading} rate={mediaRate} visible={!clipStaged}/>
  {/if}
  {#if settings.get('player.visualizer_full')}
    <!-- спектр звука тихо лежит на дне, за управлением и текстом (Плеер → Вид) -->
    <div class="viz" aria-hidden="true" transition:fade={{ duration: 400 }}><Wave height={140} color="rgba(255, 255, 255, 0.09)" fps={30} /></div>
  {/if}

  <header data-tauri-drag-region={away ? undefined : ""}>
    <!-- «чёлки» по углам, как у главного окна: слева — свернуть, справа — кнопки окна -->
    <div class="notch left fullscreen-control top-control" inert={away}>
      {#if quiet}
        <button class="collapse restore-controls" aria-label={t('Показать управление')} title={t('Показать управление')} onclick={() => setLargeArt(false)}>
          <Icon name="x" size={20} />
        </button>
      {:else}
        <button class="collapse" aria-label={t('Свернуть')} title={t('Свернуть')} onclick={() => lyrics.close()}>
          <Icon name="chevronDown" size={20} />
        </button>
        {#if track && !clipStaged && !lyricPick.on && !card}
          <button class="collapse show-queue" aria-label={t('Очередь')} title={t('Очередь')} aria-pressed={queueOpen} onclick={() => setQueue(!queueOpen)}>
            <Icon name="queue" size={18} />
          </button>
          <button class="collapse large-cover" aria-label={t('Крупная обложка')} title={t('Крупная обложка')} onclick={() => setLargeArt(true)}>
            <Icon name="expand" size={17} />
          </button>
        {/if}
      {/if}
    </div>
    <div class="center">
      {#if !quiet && !withCol && !clipStaged && track}
        <!-- «только текст»: сверху плашка с обложкой, названием и исполнителем -->
        <div class="pill player-material player-material-dark" transition:fade={{ duration: 200 }}>
          <Cover url={track.cover_url} size={30} radius="50%" />
          <span>
            <b class="selectable">{title}</b>
            <small class="selectable">{shown?.artist ?? track.artist}</small>
            <FixedTempoBadge controlsVisible={!away} />
          </span>
        </div>
      {/if}
    </div>
    <div class="win fullscreen-control top-control" inert={away}><div class="notch right"><WindowControls extras={false} /></div></div>
  </header>

  {#snippet pickbar()}
    {#if lyricPick.on}
      <div class="pickbar" role="toolbar" aria-label={t('Карточка со строками')} transition:pop={{ y: 10 }}>
        <span class="pick-n">{t('Выбрано {n} из {max}', { n: lyricPick.picked.length, max: LYRIC_MAX_LINES })}</span>
        <button class="pick-btn" onclick={() => lyricPick.cancel()}>{t('Отмена')}</button>
        <button class="pick-btn main" disabled={!lyricPick.picked.length} onclick={makeCard}>{t('Сделать карточку')}</button>
      </div>
    {/if}
  {/snippet}

  {#snippet artists()}
    {#if avatar && !shown}<img src={offline.src(avatar)} alt="" />{/if}
    {#if shown}<span>{shown.artist}</span>{/if}
    {#if track}
      <!-- у перезалива весь хвост «· залил <ник>» мельче и тише настоящего артиста -->
      <span class:by={shown}
        >{#if shown}&nbsp;· {t('залил')}&nbsp;{/if}{#each track.artists as a, i (a.ref + i)}{#if i},&nbsp;{/if}<span
            class="link"
            role="link"
            tabindex="0"
            onclick={() => openArtist(a.ref)}
            onkeydown={(e) => e.key === 'Enter' && openArtist(a.ref)}>{a.name}</span
          >{:else}{track.artist}{/each}</span
      >
    {/if}
  {/snippet}

  {#if quiet && track}
    <div class="quiet-player">
      <div class="quiet-art-area">
        <button class="art" aria-label={t('Показать управление')} onclick={() => setLargeArt(false)}>
          <Cover url={track.cover_url} size={1024} radius="14px" />
        </button>
      </div>
      <div class="quiet-meta">
        <div class="quiet-copy">
          <h1 {title}>{title}</h1>
          <p title={shown?.artist ?? track.artist}>{shown?.artist ?? track.artist}</p>
          {#if player.error}<p role="alert">{player.error}</p>{/if}
        </div>
        {@render control('play')}
      </div>
    </div>
  {:else}
  {#if clipStaged}
    <!-- режим клипа: кадр 16:9 сверху по центру, размеры — player/clip-layout.ts; ClipStage не переезжает между
         видами (иначе iframe перезагрузился бы), меняются только размеры и соседняя колонка текста -->
    <div class="clip-body" class:side={clipSide} style:--top="{clipBox.top}px">
      <section class="clip-main" style:width="{clipBox.frameW}px">
        <div class="frame" style:height="{clipBox.frameH}px">
          <!-- клип YouTube со своим звуком; пока открыто меню или карточка, видео на паузе и спрятано -->
          <ClipStage covered={clipCovered} />
        </div>
        {#if track && clipWords && clipBox.rows}
          <div class="clip-lines" style:height="{clipBox.linesH}px">
            {#key track.ref}<ClipLines trackRef={track.ref} rows={clipBox.rows} />{/key}
          </div>
        {/if}
        <div class="clip-meta" class:compact={clipBox.compact} style:height="{clipBox.compact ? clipMeta.compact : clipMeta.full}px">
          <p class="who credits">
            <b class="ttl selectable" {title} use:replay={track?.ref}>{title}</b>
            <!-- ошибка воспроизведения (как `.err` в обычном виде): на месте артистов, чтобы не двигать раскладку кадра -->
            {#if player.error}<span class="artists clip-err" role="alert" title={player.error}>{player.error}</span>
            {:else}<span class="artists selectable">{@render artists()}</span>{/if}
          </p>
          {#if clipVideo}
            <div class="clip-src fullscreen-control bottom-control" inert={away}>
              {#if clipVideo.phase === 'cued' || clipVideo.phase === 'yielded'}
                <button class="leave" type="button" onclick={() => clips.ctl.startFromButton()}>{t('Смотреть вместо воспроизведения')}</button>
              {/if}
              {#if clips.buffering || (clipVideo.phase !== 'cued' && clipVideo.phase !== 'yielded')}
              <span class="tag" title={clipVideo.video.channel ? `YouTube · ${clipVideo.video.channel}` : 'YouTube'}>
                <Icon name="video" size={14} />
                {clipPhaseText(clipVideo.phase) || 'YouTube'}
              </span>
              {/if}
              <button type="button" class="leave" title={t('Вернуться к треку')} onclick={() => clips.ctl.skip()}>
                <Icon name="x" size={14} />{t('К треку')}
              </button>
            </div>
          {/if}
        </div>
        <div class="seek timeline fullscreen-control" bind:this={timelineNode} inert={away || !timelineReady} bind:offsetHeight={seekH}>
          {#if driving}<ClipSeek onscrub={ms => { scrubbing = ms !== null }} />
          {:else}<SeekBar onscrub={ms => { scrubbing = ms !== null }} />{/if}
          {@render upcomingLine()}
        </div>
      </section>
      {#if track && clipSide}
        <section class="clip-text" style:width="{clipBox.textW}px">
          {#key track.ref}<ClipLines trackRef={track.ref} mode="full" />{/key}
          {@render pickbar()}
        </section>
      {/if}
    </div>
  {:else}
  <div class="body" class:queued={queueOpen} class:text={withText && withCol && !queueOpen} class:only-text={!withCol}>
    {#if withCol}
    <section class="col" transition:fade={{ duration: 220 }}>
      <div class="art">
        <Cover url={track?.cover_url} size={640} radius="14px" />
      </div>
      {#if clips.local}<p class="clip-local">{t('Локальное видео · играет звук Sonar')}</p>{/if}

      <div class="cover-credits credits">
        <h1
          class="selectable"
          title={title}
          use:replay={track?.ref}
          use:fitTitle={{ lines: withText ? COMPACT_LINES : FULL_LINES, text: title }}
        >{title}</h1>
        <p class="artist selectable" use:replay={track?.ref}>{@render artists()}</p>
      </div>
      <div class="own-slot fullscreen-control bottom-control" inert={away}><OwnSoundChip onopen={() => speed?.show()} /></div>
      <WhyLine {track} />
      <FixedTempoBadge controlsVisible={!away} />

      <div class="seek timeline fullscreen-control" bind:this={timelineNode} inert={away || !timelineReady}><SeekBar onscrub={ms => { scrubbing = ms !== null }} />{@render upcomingLine()}</div>

      {#if player.error}<p class="err">{player.error}</p>{/if}
    </section>
    {/if}

    {#if queueOpen}
      <SidePane queueOnly bind:this={queuePane} />
    {:else if withText}
      <section class="lyrics-col">
        <!-- на каждый текст — свежий экран: прокрутка, часы и текущая строка не тянутся с прошлого трека -->
        {#key lyrics.data}
          <div class="lyr-in"><LyricsView /></div>
        {/key}
        {@render pickbar()}
      </section>
    {/if}
  </div>
  {/if}

  <!-- одна раскладка во всех видах (PACK_3 §3, порядок — controls-layout.ts): слева трек, по центру транспорт,
       справа громкость, текст и звук; переключение Т ничего не двигает -->
  <footer class="fullscreen-control bottom-control" inert={away} bind:offsetHeight={footerH}>
    <div class="group left player-material player-material-dark">
      {#if track}{#each trackGroup as b (b)}{@render control(b)}{/each}{/if}
    </div>
    <div class="transport player-material player-material-dark">
      {#each transport as b (b)}{@render control(b)}{/each}
    </div>
    <div class="right">
      <Volume inline />
      <!-- сведение, скорость и звук трека: плашка «Свой звук» открывает всплывашку скорости -->
      <div class="group speed-slot player-material player-material-dark">{#each screenGroup as b (b)}{@render control(b)}{/each}</div>
    </div>
  </footer>
  {/if}

  {#snippet control(b: ControlButton)}
    {#if b === 'repeat'}
      <IconButton
        icon={repeatIcon(player.repeat)}
        label={repeatLabel(player.repeat)}
        active={player.repeat !== 'off'}
        toggle
        disabled={!track}
        onclick={() => player.cycleRepeat()}
      />
    {:else if b === 'previous'}
      <IconButton icon="prev" label={t('Назад')} filled disabled={!track} onclick={() => (driving ? clips.prev() : player.prev())} />
    {:else if b === 'play'}
      {@const on = driving ? clips.videoWant : player.playing}
      <!-- пока источник — видео, кнопка ставит на паузу и запускает его, а не музыку -->
      <button
        class="play"
        class:loading={driving ? false : player.loading}
        aria-label={on ? t('Пауза') : t('Играть')}
        title={on ? t('Пауза') : t('Играть')}
        disabled={!track}
        onclick={pressPlay}
      >
        <PlayPause playing={on} size={30} />
      </button>
    {:else if b === 'next'}
      <IconButton icon="next" label={t('Вперёд')} filled disabled={!track} onclick={() => void player.command('next')} />
    {:else if b === 'shuffle'}
      <IconButton icon="shuffle" label={shuffleLabel(player.shuffle)} toggle active={player.shuffle} disabled={!track} onclick={() => player.toggleShuffle()} />
    {:else if b === 'like' && track}
      <button
        class="g-btn heart"
        class:on={liked}
        aria-label={liked ? t('Удалить из Любимых') : t('В Любимые')}
        aria-pressed={liked}
        title={liked ? t('Удалить из Любимых') : t('В Любимые')}
        onclick={() => track && library.toggleLike(track)}
      >
        <span class="ic" use:pulse={liked}><Icon name="heart" size={18} /><span class="heart-fill"><Icon name="heart" size={18} filled /></span></span>
      </button>
    {:else if b === 'add' && track}
      <button
        class="g-btn"
        aria-label={t('Добавить в плейлист')}
        title={t('Добавить в плейлист')}
        onclick={(e) => track && trackMenu.openAt({ track }, e.currentTarget, 'playlists')}
      >
        <Icon name="plus" size={18} />
      </button>
    {:else if b === 'more' && track}
      <button
        class="g-btn more"
        aria-label={moreTitle}
        title={moreTitle}
        aria-haspopup="menu"
        onclick={(e) => track && trackMenu.openAt({ track, playerVideo: true }, e.currentTarget)}
      >
        <Icon name="dots" size={18} />
        {#if dlNote}<span class="mark" class:busy={dlBusy} class:done={dl === 'done'} class:failed={dl === 'failed'} aria-hidden="true"></span>{/if}
      </button>
    {:else if b === 'lyrics'}
      {#if clips.released}
        <button
          class="g-btn"
          class:on={!clipsOff && clips.enabled}
          disabled={clipsOff}
          aria-label={clipsOff ? t('Клипы') + ': ' + t('Выключено') : t('Клипы')}
          aria-pressed={clipMenuOn ? undefined : clips.enabled}
          aria-haspopup={clipMenuOn ? 'menu' : undefined}
          aria-expanded={clipMenuOn ? !!clipMenu : undefined}
          title={clipsOff ? t('Клипы') + ': ' + t('Выключено') : clipMenuOn ? t('Клип: другой, ссылка, начало песни') : clips.enabled ? t('Клипы включены — нажми, чтобы выключить') : t('Клипы')}
          onclick={videoButton}
        >
          <Icon name="video" size={18} />
        </button>
      {/if}
      <button
        class="g-btn"
        class:on={!!menuAt}
        aria-label={t('Вид и текст')}
        aria-expanded={!!menuAt}
        aria-haspopup="dialog"
        title={t('Вид и текст')}
        onclick={showMenuButton}
      >
        <Icon name="lyrics" size={18} />
      </button>
    {:else if b === 'sound'}
      <!-- Смена источника меняет доступность, но не пересоздаёт сами кнопки и их панели. -->
      <span class:na={driving} class="sound-wrap" title={driving ? t('Сведение и скорость не действуют на звук клипа YouTube') : undefined}>
        {#if driving}<span class="sr">{t('Сведение и скорость не действуют на звук клипа YouTube')}</span>{/if}
        <span class="na-in" inert={driving}><BlendButton /><SpeedButton bind:this={speed} /></span>
      </span>
    {/if}
  {/snippet}

  {#if clipMenu && !clipsOff}
    <ClipMenu anchor={clipMenu} onclose={closeClipMenu} />
  {/if}
  {#if menuAt}
    <LyricsMenu currentView={effectiveView} onview={changeView} at={menuAt === 'button' ? null : menuAt} opener={menuTrigger} onclose={closeMenu} />
  {/if}
  {#if card}
    <LyricCardDialog lines={card.lines} track={card.track} onclose={() => (card = null)} />
  {/if}
</div>

<style>
  .lyr-in {
    height: 100%;
    min-height: 0;
    animation: lyr-in 0.45s var(--ease);
  }
  @keyframes lyr-in {
    from {
      opacity: 0;
    }
  }
  .fs {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    grid-template-rows: auto minmax(0, 1fr) auto;
    background: #070708;
    overflow: hidden;
    color: #fff;
  }
  header,
  .body,
  footer {
    position: relative;
  }
  /* ArtBackdrop сохраняет цвета обложки независимо от темы интерфейса. */
  :global(.neutral-cover) .clip-poster { --clip-gray: 1; }
  .clip-poster:global(.loaded) { opacity: 1; }
  .clip-poster {
    opacity: 0;
    position: absolute;
    inset: -10%;
    width: 120%;
    height: 120%;
    object-fit: cover;
    filter: blur(60px) brightness(.42) grayscale(var(--clip-gray, 0));
    pointer-events: none;
  }
  .viz {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    pointer-events: none;
    mask-image: linear-gradient(to top, #000 40%, transparent);
  }
  header {
    display: grid;
    grid-template-columns: 1fr auto 1fr;
    align-items: start;
    padding: 0;
    min-height: 52px;
  }
  /* чёлка: тёмная плашка в углу окна, нижний угол скруглён, а с соседними краями она сходится
     вогнутыми скруглениями (как вырез в главном окне, lib/notch) */
  .notch {
    --nb: rgba(6, 6, 8, 0.78);
    --r: 14px;
    position: relative;
    display: flex;
    align-items: center;
    padding: var(--sp-1) 6px;
    background: var(--nb);
    backdrop-filter: blur(18px);
    -webkit-backdrop-filter: blur(18px);
  }
  .notch.left {
    justify-self: start;
    border-bottom-right-radius: var(--r);
  }
  .notch.right {
    border-bottom-left-radius: var(--r);
  }
  .notch::before,
  .notch::after {
    content: '';
    position: absolute;
    width: var(--r);
    height: var(--r);
    pointer-events: none;
  }
  .notch.left::before {
    top: 0;
    left: 100%;
    background: radial-gradient(circle at 100% 100%, transparent calc(var(--r) - 0.5px), var(--nb) var(--r));
  }
  .notch.left::after {
    top: 100%;
    left: 0;
    background: radial-gradient(circle at 100% 100%, transparent calc(var(--r) - 0.5px), var(--nb) var(--r));
  }
  .notch.right::before {
    top: 0;
    right: 100%;
    background: radial-gradient(circle at 0 100%, transparent calc(var(--r) - 0.5px), var(--nb) var(--r));
  }
  .notch.right::after {
    top: 100%;
    right: 0;
    background: radial-gradient(circle at 0 100%, transparent calc(var(--r) - 0.5px), var(--nb) var(--r));
  }
  .win {
    display: flex;
    justify-content: flex-end;
  }
  .win :global(.ctl) {
    color: rgba(255, 255, 255, 0.6);
  }
  .collapse {
    display: grid;
    place-items: center;
    width: 34px;
    height: 28px;
    border-radius: 8px;
    color: rgba(255, 255, 255, 0.6);
    transition: color var(--fast) var(--ease);
  }
  .collapse:hover, .collapse[aria-pressed=true] {
    color: #fff;
  }
  .center {
    display: flex;
    flex-direction: column;
    align-items: center;
  }
  .pill {
    display: flex;
    align-items: center;
    gap: 10px;
    max-width: 420px;
    margin-top: 2px;
    padding: var(--sp-1) var(--sp-4) var(--sp-1) var(--sp-1);
    border-radius: 999px;
    background: var(--material-bg);
    backdrop-filter: var(--material-backdrop);
  }
  .pill span {
    display: flex;
    flex-direction: column;
    min-width: 0;
    line-height: 1.2;
  }
  .pill b,
  .pill small {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .pill b {
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .pill small {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: rgba(255, 255, 255, 0.65);
  }

  .body {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    justify-items: center;
    align-items: center;
    min-height: 0;
    padding: 0 var(--sp-7);
    gap: var(--sp-8);
  }
  .col > .art { touch-action: pinch-zoom; }
  .body.queued {
    --art: min(55vh, 528px, 40vw, max(120px, calc(100vh - var(--controls-height) - 124px - 72px * var(--fs, 1))));
    grid-template-columns: var(--art) minmax(0, clamp(376px, 39vw, 572px));
    grid-template-rows: minmax(0, 1fr);
    justify-content: center;
    justify-items: stretch;
    gap: clamp(20px, 4vw, 72px);
    padding-block: var(--sp-3);
  }
  .body.queued .col { --art: inherit; }
  .body.queued :global(.pane) { align-self: stretch; min-width: 0; }
  @media (max-width: 779px) {
    .body.queued { grid-template-columns: minmax(0, 528px); padding-inline: var(--sp-3); }
    .body.queued .col { display: none; }
  }
  /* обложка и текст — одна пара по центру окна (владелец 2026-11-25): колонка текста чуть шире обложки,
     а не половина окна — иначе короткие строки жмутся к середине, а справа пусто */
  .body.text {
    --art: min(57vh, 528px, 41vw); /* +~8 % (2026-11-18) и ещё +10 % (2026-11-22) — владелец */
    grid-template-columns: var(--art) minmax(0, calc(var(--art) * 1.15));
    justify-content: center;
    justify-items: stretch;
  }
  /* только текст: широкая колонка по центру */
  .body.only-text {
    justify-items: center;
  }
  .body.only-text .lyrics-col {
    width: min(900px, 100%);
    max-width: none;
  }
  .col {
    --available-art: max(120px, calc(100vh - var(--controls-height) - 124px - 72px * var(--fs, 1)));
    --art: min(62vh, 616px, 77vw, var(--available-art)); /* +10 % (владелец 2026-11-22) */
    display: flex;
    flex-direction: column;
    align-items: center;
    width: var(--art);
    min-width: 0;
    animation: col-in 0.45s var(--ease);
  }
  /* режим клипа: шапка — только чёлки по углам поверх, кадр сам обходит их (clip-layout.ts) */
  .fs.clipmode {
    grid-template-rows: minmax(0, 1fr) auto;
  }
  .fs.clipmode > header {
    position: absolute;
    top: 0;
    left: 0;
    right: 0;
    z-index: 3;
    pointer-events: none;
  }
  /* клики ловят только сами чёлки: пустые части шапки (столбец .win на всю 1fr-ширину, .center) не должны
     перекрывать верх iframe — кадр не маскируем */
  .fs.clipmode > header > :global(*) {
    pointer-events: none;
  }
  .fs.clipmode > header .win {
    justify-self: end;
  }
  .fs.clipmode > header .notch {
    pointer-events: auto;
  }
  .clip-body {
    position: relative;
    display: flex;
    justify-content: center;
    align-items: center;
    gap: 32px;
    min-height: 0;
    padding: var(--top) 24px 8px;
    box-sizing: border-box;
  }
  .clip-body.side {
    align-items: stretch;
  }
  .clip-main {
    display: flex;
    flex-direction: column;
    flex: none;
    align-self: center;
    min-width: 0;
  }
  .frame {
    flex: none;
    width: 100%;
  }
  .clip-main, .frame { transition: width 180ms ease-out, height 180ms ease-out; }
  .clip-lines {
    flex: none;
    margin-top: 12px;
  }
  .clip-meta {
    flex: none;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-4);
    min-width: 0;
    margin-top: 10px;
  }
  .who {
    display: flex;
    flex-direction: column;
    gap: 2px;
    flex: 1;
    min-width: 0;
    margin: 0;
  }
  .credits {
    position: relative;
    top: 4px;
  }
  .cover-credits {
    display: flex;
    flex-direction: column;
    align-items: center;
    width: 100%;
    min-width: 0;
  }
  .compact .who {
    flex-direction: row;
    align-items: baseline;
    gap: var(--sp-2);
  }
  .ttl {
    max-width: 100%;
    font-size: calc(20px * var(--fs, 1));
    font-weight: 800;
    line-height: 1.2;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .compact .ttl {
    flex: 0 1 auto;
    min-width: 0;
    font-size: calc(17px * var(--fs, 1));
  }
  .artists {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    line-height: 1.3;
    color: rgba(255, 255, 255, 0.6);
    white-space: nowrap;
    overflow: hidden;
  }
  /* в одну строку артисты видны целиком, сжимается название (с многоточием) */
  .compact .artists {
    flex: 0 0 auto;
    max-width: 45%;
  }
  .artists.clip-err {
    display: block;
    color: var(--danger);
    text-overflow: ellipsis;
  }
  .artists img {
    width: 16px;
    height: 16px;
    border-radius: 50%;
    object-fit: cover;
  }
  .artists .by {
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .clip-main .seek {
    margin-top: 6px;
  }
  .clip-src {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    flex: none;
    max-width: 55%;
    min-width: 0;
  }
  .tag,
  .leave {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 24px;
    padding: 0 10px;
    border-radius: 999px;
    font-size: var(--fs-meta);
    white-space: nowrap;
  }
  .tag {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    color: rgba(255, 255, 255, 0.7);
    background: rgba(255, 255, 255, 0.07);
  }
  .leave {
    flex: none;
    font-weight: 600;
    color: #fff;
    background: rgba(255, 255, 255, 0.12);
    transition: background var(--fast) var(--ease);
  }
  .leave:hover {
    background: rgba(255, 255, 255, 0.2);
  }
  .clip-text {
    position: relative;
    flex: none;
    min-height: 0;
  }
  /* сведение и скорость, пока звучит клип: видны, но не нажимаются — причина в подсказке */
  .sound-wrap { display: inline-flex; position: relative; }
  .na {
    opacity: 0.35;
    cursor: not-allowed;
  }
  .na-in {
    display: inline-flex;
    gap: var(--sp-1);
  }
  .sr {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
    white-space: nowrap;
  }
  .clip-local {
    margin: var(--sp-2) 0 0;
    font-size: var(--fs-2);
    color: rgba(255, 255, 255, 0.65);
  }
  .body.text .col {
    --art: inherit; /* размер — от .body.text: по нему же считается ширина колонки текста */
  }
  @keyframes col-in {
    from {
      opacity: 0.4;
      transform: translateX(24px);
    }
  }
  .lyrics-col {
    position: relative;
    height: 100%;
    min-height: 0;
    max-width: 720px;
    animation: text-in 0.5s var(--ease);
  }
  /* полоса выбора строк для карточки — внизу колонки текста */
  .pickbar {
    position: absolute;
    left: 50%;
    bottom: var(--sp-4);
    translate: -50% 0;
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    padding: 6px 6px 6px var(--sp-4);
    border-radius: 999px;
    background: rgba(0, 0, 0, 0.55);
    backdrop-filter: blur(18px) saturate(1.2);
    -webkit-backdrop-filter: blur(18px) saturate(1.2);
    border: 1px solid rgba(255, 255, 255, 0.12);
    white-space: nowrap;
    z-index: 2;
  }
  .pick-n {
    color: rgba(255, 255, 255, 0.75);
    font-size: var(--fs-2);
    font-variant-numeric: tabular-nums;
    margin-right: var(--sp-2);
  }
  .pick-btn {
    height: var(--ctl-s);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    font-weight: 600;
    color: #fff;
    background: rgba(255, 255, 255, 0.1);
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .pick-btn:hover:not(:disabled) {
    background: rgba(255, 255, 255, 0.18);
  }
  .pick-btn:active:not(:disabled) {
    transform: scale(0.96);
  }
  .pick-btn.main {
    background: #fff;
    color: #000;
  }
  .pick-btn:disabled {
    opacity: 0.45;
    cursor: default;
  }
  @keyframes text-in {
    from {
      opacity: 0;
      transform: translateX(-16px);
    }
  }
  .quiet-player {
    position: relative;
    grid-row: 2 / -1;
    align-self: stretch;
    display: grid;
    place-items: center;
    grid-template-rows: minmax(0, 1fr) auto;
    gap: clamp(8px, 2.2vh, 24px);
    padding: 4px 16px clamp(12px, 4vh, 48px);
    min-height: 0;
    min-width: 0;
  }
  .quiet-art-area {
    container-type: size;
    place-self: stretch;
    display: grid;
    place-items: center;
  }
  .quiet-player .art {
    height: min(100cqi, 100cqb);
    width: min(100cqi, 100cqb);
    cursor: zoom-out;
  }
  .quiet-player .art :global(.cover) { position: absolute; inset: 0; }
  .quiet-player .art :global(.ph svg) { width: 44%; height: 44%; }
  .quiet-meta {
    display: flex;
    align-items: center;
    width: min(100%, max(360px, 76vh));
    gap: 16px;
    min-width: 0;
  }
  .quiet-copy { flex: 1; min-width: 0; }
  .quiet-copy h1, .quiet-copy p {
    display: block;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: left;
    margin: 0;
  }
  .quiet-copy h1 { font-size: calc(21px * var(--fs, 1)); line-height: 1.25; }
  .quiet-copy p { margin-top: 3px; font-size: calc(14px * var(--fs, 1)); opacity: .8; }
  .quiet-player button.play { flex: none; }
  .quiet-player button:focus-visible { outline: 2px solid currentColor; outline-offset: 4px; }
  .art {
    position: relative;
    width: var(--art);
    height: var(--art);
    border-radius: 14px;
    overflow: hidden;
    box-shadow: 0 24px 60px -20px rgba(0, 0, 0, 0.8);
  }
  .art :global(.cover),
  .art :global(img) {
    width: 100% !important;
    height: 100% !important;
  }
  h1 {
    max-width: 100%;
    margin: 22px 0 0;
    font-size: calc(22px * var(--fs, 1) * var(--title-scale, 1));
    font-weight: 800;
    line-height: 1.2;
    text-align: center;
    /* до 4 строк со ступенями шрифта (lib/fit-title.ts), с текстом песни — 2; троеточие только после них */
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: var(--title-lines, 2);
    line-clamp: var(--title-lines, 2);
    overflow: hidden;
    overflow-wrap: anywhere;
  }
  .artist {
    display: flex;
    align-items: center;
    gap: 6px;
    max-width: 100%;
    margin: 6px 0 0;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: rgba(255, 255, 255, 0.6);
    white-space: nowrap;
    overflow: hidden;
  }
  /* перезалив: «· залил …» — тише имени настоящего артиста */
  .artist .by {
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .artist img {
    width: 16px;
    height: 16px;
    border-radius: 50%;
    object-fit: cover;
  }
  .link {
    cursor: pointer;
  }
  .link:hover {
    color: #fff;
    text-decoration: underline;
    text-underline-offset: 2px;
  }
  .upcoming {
    display: flex;
    align-items: baseline;
    justify-content: center;
    gap: 0.55em;
    min-width: 0;
    color: rgb(255 255 255 / 82%);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.35;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }
  .upcoming .song {
    overflow: hidden;
    text-overflow: ellipsis;
    color: white;
  }
  .seek {
    width: 100%;
    margin-top: 18px;
  }
  .seek :global(.t) {
    color: rgba(255, 255, 255, 0.7);
    font-size: calc(11px * var(--fs, 1));
    min-width: 30px;
  }
  .seek :global(.s-wave_bars .bars:not(.past) i) {
    background: rgba(255, 255, 255, 0.4);
  }
  .seek :global(.s-wave_bars .bars.past i) {
    background: white;
  }
  .seek :global(.seek:not(.s-wave_bars):not(.s-wavy):not(.s-bare):not(.s-groove) input) {
    background: linear-gradient(to right, #fff var(--fill), rgba(255, 255, 255, 0.22) var(--fill));
  }
  /* транспорт — капсула по центру низа, как на iPhone (PACK_3 §3) */
  .transport {
    display: flex;
    align-items: center;
    gap: 22px;
    padding: var(--sp-1) var(--sp-5);
    border-radius: 999px;
    background: var(--material-bg);
    backdrop-filter: var(--material-backdrop);
    border: 1px solid rgba(255, 255, 255, 0.08);
  }
  .transport :global(.icon-btn) {
    color: rgba(255, 255, 255, 0.85);
  }
  /* повтор и перемешивание: выкл — заметно тусклее, вкл — акцент с кружком и точкой (IconButton toggle) */
  .transport :global(.icon-btn.toggle:not(.active)) {
    color: rgba(255, 255, 255, 0.5);
  }
  .transport :global(.icon-btn.toggle.active) {
    color: var(--accent);
  }
  /* группы по краям: слева трек (♥ ＋ ⬇), справа текст и звук */
  .group {
    display: flex;
    align-items: center;
    gap: var(--sp-1);
    padding: var(--sp-1);
    border-radius: 999px;
    background: var(--material-bg);
    backdrop-filter: var(--material-backdrop);
    border: 1px solid rgba(255, 255, 255, 0.08);
  }
  .group:empty {
    visibility: hidden;
  }
  .group.left {
    justify-self: start;
  }
  .g-btn {
    display: grid;
    place-items: center;
    width: var(--ctl-m);
    height: var(--ctl-m);
    border-radius: 50%;
    color: rgba(255, 255, 255, 0.65);
    transition:
      transform var(--fast) var(--ease),
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .g-btn:hover:not(:disabled) {
    color: #fff;
    background: rgba(255, 255, 255, 0.08);
  }
  .g-btn.on {
    color: var(--accent);
  }
  .g-btn.heart { color: #eee; }
  .g-btn.heart.on { color: color-mix(in srgb, var(--accent) 55%, white); }
  .heart .ic { position: relative; }
  /* У незалитого Classic-значка только обводка, общий стиль сердца обнуляет ее в покое. */
  .clipmode .heart > .ic > :global(svg.i-heart[fill='none']) {
    stroke-width: var(--icon-stroke, 2);
  }
  .clipmode .heart:is(:hover, :focus-visible) > .ic > :global(svg.i-heart[fill='none']) {
    stroke-width: max(1.5, calc(var(--icon-stroke, 2) + .25));
  }
  .heart-fill { position: absolute; inset: 0; opacity: 0; transition: opacity 150ms ease-out; }
  .heart:is(:hover, :focus-visible):not(.on) .heart-fill { opacity: .52; }
  .heart.on .heart-fill { opacity: 1; }
  .heart:focus-visible { outline: 2px solid #fff; outline-offset: 2px; }
  @media (prefers-reduced-motion: reduce) { .heart-fill, .clip-main, .frame { transition: none; } }
  :global(.no-motion) :is(.heart-fill,.clip-main,.frame) { transition: none; }
  .g-btn:active:not(:disabled) {
    transform: scale(0.9);
  }
  .g-btn:disabled {
    opacity: 0.35;
    cursor: default;
  }
  /* метка скачивания на «⋯»: точка — в очереди / качается (мигает), скачан (акцент), не скачалось (красная) */
  .g-btn.more {
    position: relative;
  }
  .mark {
    position: absolute;
    top: 6px;
    right: 6px;
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: rgba(255, 255, 255, 0.7);
  }
  .mark.busy {
    animation: pulse 1s ease-in-out infinite;
  }
  .mark.done {
    background: var(--accent);
  }
  .mark.failed {
    background: var(--danger);
  }
  .play {
    display: grid;
    place-items: center;
    width: 48px;
    height: var(--ctl-l);
    color: #fff;
    transition: transform var(--fast) var(--ease);
  }
  .play:active:not(:disabled) {
    transform: scale(0.9);
  }
  .play:disabled {
    opacity: 0.35;
    cursor: default;
  }
  .play.loading {
    animation: pulse 1s ease-in-out infinite;
  }
  @keyframes pulse {
    50% {
      opacity: 0.5;
    }
  }
  .err {
    margin: 10px 0 0;
    color: var(--danger);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }

  footer {
    display: grid;
    grid-template-columns: 1fr auto 1fr;
    align-items: center;
    gap: var(--sp-4);
    padding: 6px var(--sp-4) 14px;
  }
  footer > .right {
    justify-self: end;
    display: flex;
    align-items: center;
    gap: var(--sp-4);
  }
  /* На узком экране ширина транспорта не должна сдвигать полосу времени. */
  @media (max-width: 830px) {
    .fs { grid-template-columns: minmax(0, 1fr); }
    footer {
      grid-template-columns: auto minmax(0, 1fr);
      gap: 8px;
      padding-inline: 10px;
    }
    footer > .transport { grid-column: 1 / -1; grid-row: 1; justify-self: center; }
    .col { --art: min(52vh, 77vw, var(--available-art)); }
  }
  @media (max-width: 535px) {
    footer { grid-template-columns: minmax(0, 1fr) auto; }
    footer > .right { display: contents; }
    footer > .right :global(.vol.inline) { width: min(60vw, 220px); grid-column: 1 / -1; grid-row: 3; justify-self: center; }
    footer > .left { justify-self: start; }
    footer > .right > .speed-slot { justify-self: end; }
    .col { --art: min(46vh, 77vw, var(--available-art)); }
  }
  /* кнопка скорости на тёмном фоне — светлая, всплывашка остаётся в теме приложения */
  .speed-slot {
    gap: var(--sp-1);
    /* Сдвигаем только правую кромку подложки, а не кнопки, громкость или центральный транспорт. */
    padding-inline-end: var(--sp-2);
    margin-inline-end: calc(-1 * var(--sp-1));
  }
  .speed-slot :global(:is(.speed, .blend)) {
    color: rgba(255, 255, 255, 0.6);
  }
  .speed-slot :global(:is(.speed, .blend):hover),
  .speed-slot :global(:is(.speed, .blend).open),
  .speed-slot :global(:is(.speed, .blend).active) {
    color: #fff;
  }
  .speed-slot :global(.speed.active) {
    background: rgba(255, 255, 255, 0.14);
    box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.1);
  }
  .own-slot > :global(.own) {
    margin-top: 10px;
  }
  @media (prefers-reduced-motion: reduce) {
    .col,
    .lyrics-col,
    .play.loading,
    .mark.busy {
      animation: none;
    }
  }
  .ic {
    display: grid;
    place-items: center;
  }
  .fullscreen-control {
    transition: opacity 140ms var(--ease), transform 140ms var(--ease);
  }
  .away, .away :global(*) { cursor: none; }
  .away .fullscreen-control {
    opacity: 0;
    pointer-events: none;
    transition-duration: 300ms;
  }
  .timeline.fullscreen-control {
    transition: opacity 160ms var(--ease) 90ms;
  }
  .timeline[inert] { pointer-events: none; }
  .away .timeline.fullscreen-control {
    transition-duration: 140ms;
    transition-delay: 0ms;
  }
  @media (prefers-reduced-motion: reduce) {
    .timeline.fullscreen-control, .away .timeline.fullscreen-control { transition: none; }
  }
  :global(.no-motion) .timeline.fullscreen-control,
  :global(.no-motion) .away .timeline.fullscreen-control { transition: none; }
  .away .top-control { transform: translateY(-6px); }
  .away .bottom-control { transform: translateY(6px); }
  @media (prefers-reduced-motion: reduce) {
    .away .top-control, .away .bottom-control { transform: none; }
  }
  :global(.no-motion) .away :is(.top-control, .bottom-control) { transform: none; }
</style>
