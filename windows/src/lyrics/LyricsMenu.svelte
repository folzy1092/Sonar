<script lang="ts">
  import { tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import type { IconName } from '../components/icons'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { pop, reducedMotion, slide } from '../lib/motion'
  import { indicator } from '../lib/indicator'
  import Switch from '../components/settings/Switch.svelte'
  import { toMs } from './core/offset'
  import type { LyricsRefreshOutcome } from './core/types'
  import { lyricPick } from './lyric-pick.svelte'
  import { lyrics, lyricsAnimations, lyricsSizes, lyricsStyles, type LyricsViewMode, type LyricsAnimation, type LyricsStyle } from './lyrics.svelte'

  import LocalVideoControls from '../components/LocalVideoControls.svelte'
  import ManualClipLink from '../components/ManualClipLink.svelte'
  import OffsetSlider from '../components/OffsetSlider.svelte'
  import SonarSelect from '../components/SonarSelect.svelte'
  import { deviceVideo } from '../lib/local-video/device.svelte'
  import { clips } from '../lib/clips/session.svelte'
  let { at, opener, onclose, trackRef, currentView = lyrics.view, onview = (v: LyricsViewMode) => lyrics.setView(v), clipTextNote = '' }: { currentView?: LyricsViewMode; onview?: (v: LyricsViewMode) => void; trackRef?: string; clipTextNote?: string; at: { x: number; y: number } | null; opener: HTMLElement | null; onclose: (restoreFocus?: boolean) => void } = $props()
  let el = $state<HTMLDivElement>()
  let videoBody = $state<HTMLDivElement>()
  let down = $state(false)
  const uid = $props.id()
  let list = $state<'style' | 'motion' | 'sync' | null>(null)
  const views: { id: LyricsViewMode; icon: IconName; label: string; short: string }[] = [
    { id: 'cover', icon: 'eyeClosed', label: 'Только обложка', short: 'Обложка' },
    { id: 'both', icon: 'eye', label: 'Обложка и текст', short: 'Вместе' },
    { id: 'lyrics', icon: 'textLines', label: 'Только текст', short: 'Текст' },
  ]
  const sampleSize = { S: 15, M: 17, L: 20, XL: 24 }
  // Неподвижный образец: меняется от настройки или нового текста, а не с каждой строкой в плеере.
  const hasText = $derived(lyrics.status === 'ready' && (!trackRef || lyrics.ref === trackRef))
  const sample = $derived((hasText && lyrics.data?.lines.find((l) => l.text.trim() && !l.isBackground)?.text) || t('Здесь появится строка песни'))
  const offsetMs = $derived(toMs(lyrics.offset))
  const syncMode = $derived(lyrics.hasWords && lyrics.mode === 'words' ? 'words' : 'lines')
  const feedback: Record<LyricsRefreshOutcome, string> = {
    found: 'Текст найден', current: 'Текст актуален', text_updated: 'Текст обновлён',
    sync_updated: 'Синхронизация обновлена', missing: 'Текст не найден',
    retained: 'Оставили текущий текст', error: 'Не удалось проверить', superseded: 'Найти текст заново',
  }
  const searchLabel = $derived(lyrics.checking ? t('Ищу текст…') : lyrics.checkResult === 'missing' && hasText ? t('Другой текст не найден') :
    lyrics.checkResult ? t(feedback[lyrics.checkResult]) : t('Найти текст заново'))

  function adjust(ms: number) {
    lyrics.setOffset(ms / 1000)
  }

  /** Открыт ли список `which`: один на меню, открыли другой — прошлый закрылся. */
  const listOpen = (which: 'style' | 'motion' | 'sync') => ({
    get: () => list === which,
    set: (v: boolean) => { if (v) list = which; else if (list === which) list = null },
  })
  const styleList = listOpen('style'), motionList = listOpen('motion'), syncList = listOpen('sync')

  let video = $state(false)
  /** Что сейчас на фоне: клип YouTube этого трека, свой файл или ничего. */
  const videoState = $derived.by(() => {
    const v = clips.view
    if (trackRef && v.kind === 'video' && v.ref === trackRef) return 'YouTube'
    if (trackRef && deviceVideo.enabled && deviceVideo.entry(trackRef).file) return t('Свой файл')
    return t('Выключено')
  })

  function outside(e: PointerEvent) {
    const target = e.target as Node
    if (el && !el.inert && !el.contains(target) && (at || !opener?.contains(target))) onclose(false)
  }

  function onKey(e: KeyboardEvent) {
    if (e.key !== 'Escape' || !el || el.inert) return
    e.preventDefault(); e.stopImmediatePropagation()
    if (!list) { onclose(true); return }
    const group = list
    list = null
    void tick().then(() => el?.querySelector<HTMLButtonElement>(`[data-select="${group}"]`)?.focus())
  }

  // Ширина как у «Сведения». Меню вырастает по содержимому до края доступной области.
  const menuWidth = 340

  $effect(() => {
    const node = el, point = at, anchor = opener
    if (!node) return
    const viewport = window.visualViewport
    function place() {
      if (!node) return
      const x = viewport?.offsetLeft ?? 0, y = viewport?.offsetTop ?? 0
      const height = viewport?.height ?? innerHeight
      const right = x + (viewport?.width ?? innerWidth), bottom = y + height
      const r = point ? null : anchor?.getBoundingClientRect()
      const upperEdge = Math.min(bottom - 8, (r?.top ?? point?.y ?? bottom) - 10)
      const lowerEdge = Math.max(y + 8, (r?.bottom ?? point?.y ?? bottom) + 10)
      const above = Math.max(0, upperEdge - y - 8), below = Math.max(0, bottom - lowerEdge - 8)
      const wide = Math.max(0, Math.min(menuWidth, right - x - 16))
      const left = point?.x ?? (r?.right ?? right) + 8 - wide
      down = below > above
      node.style.width = wide + 'px'
      node.style.left = Math.max(x + 8, Math.min(left, right - wide - 8)) + 'px'
      node.style.maxHeight = Math.max(above, below) + 'px'
      node.style.top = down ? lowerEdge + 'px' : 'auto'
      node.style.bottom = down ? 'auto' : innerHeight - upperEdge + 'px'
      node.style.visibility = 'visible'
    }
    const observer = new ResizeObserver(place)
    if (anchor) observer.observe(anchor)
    window.addEventListener('resize', place)
    window.addEventListener('scroll', place, true)
    viewport?.addEventListener('resize', place)
    viewport?.addEventListener('scroll', place)
    place()
    node.focus({ preventScroll: true })
    return () => {
      observer.disconnect()
      window.removeEventListener('resize', place)
      window.removeEventListener('scroll', place, true)
      viewport?.removeEventListener('resize', place)
      viewport?.removeEventListener('scroll', place)
    }
  })
</script>

<svelte:window onpointerdowncapture={outside} onkeydowncapture={onKey} />

<div class="looks" class:down bind:this={el} data-local-menu="lyrics" role="dialog" aria-labelledby="{uid}-title" tabindex="-1"
  in:pop|global={{ y: down ? -8 : 8 }} out:pop|global={{ y: down ? -8 : 8 }} oncontextmenu={e => e.preventDefault()}>
  <header>
    <h2 id="{uid}-title">{t('Вид и текст')}</h2>
    <button class="square" title={t('Закрыть')} aria-label={t('Закрыть')} onclick={() => onclose(true)}><Icon name="x" size={18} /></button>
  </header>
  <div class="scroll">
    <section class="section" aria-labelledby="{uid}-appearance">
      <h3 class="sr-only" id="{uid}-appearance">{t('Внешний вид')}</h3>
      <div class="choices views" role="group" aria-label={t('Вид')} use:indicator={{ key: currentView, kind: 'pill' }}>
        {#each views as v (v.id)}
          <button class:on={currentView === v.id} aria-pressed={currentView === v.id} aria-label={t(v.label)} title={t(v.label)} onclick={() => onview(v.id)}>
            <Icon name={v.icon} size={16} /><span>{t(v.short)}</span>
          </button>
        {/each}
      </div>

      {#if trackRef && !clips.remotelyDisabled}
        <button class="line video-row" aria-expanded={video} aria-controls="lyrics-video" onclick={() => (video = !video)}>
          <span class="ic"><Icon name="video" size={16} /></span>
          <span class="name">{t('Видео')}</span>
          <span class="v">{videoState}</span>
          <span class="chev"><Icon name="chevronDown" size={14} /></span>
        </button>
        {#if video}
          <div class="video-body" id="lyrics-video" bind:this={videoBody} transition:slide={{ duration: 200 }}
            onintroend={() => videoBody?.scrollIntoView({ block: 'nearest', behavior: reducedMotion() ? 'auto' : 'smooth' })}>
            {#key trackRef}
              <LocalVideoControls {trackRef} />
              <ManualClipLink {trackRef} onplay={() => onclose(false)} />
            {/key}
          </div>
        {/if}
      {/if}
    </section>

    <section class="section" aria-labelledby="{uid}-lyrics">
      <h3 id="{uid}-lyrics">{t('Текст песни')}</h3>
      {#if clipTextNote}<p class="text-note" role="status">{clipTextNote}</p>{/if}
      <div class="sample">
        <div class="sample-head">
          <span id="{uid}-size" class="name">{t('Размер текста')}</span>
          <div class="choices sizes" role="group" aria-labelledby="{uid}-size" use:indicator={{ key: lyrics.size, kind: 'pill' }}>
            {#each lyricsSizes as size (size)}
              <button class:on={lyrics.size === size} aria-pressed={lyrics.size === size} onclick={() => lyrics.setSize(size)}>{size}</button>
            {/each}
          </div>
        </div>
        <p class="sample-line" title={sample} style:font-size="calc({sampleSize[lyrics.size]}px * var(--fs, 1))">{sample}</p>
      </div>

      <SonarSelect label={t('Стиль текста')} name="style" value={lyrics.style} bind:open={styleList.get, styleList.set}
        options={Object.entries(lyricsStyles).map(([id, label]) => ({ id: id as LyricsStyle, label: t(label) }))}
        onchange={(v) => lyrics.setStyle(v)} />
      <SonarSelect label={t('Анимация')} name="motion" value={lyrics.animation} bind:open={motionList.get, motionList.set}
        options={Object.entries(lyricsAnimations).map(([id, label]) => ({ id: id as LyricsAnimation, label: t(label) }))}
        onchange={(v) => lyrics.setAnimation(v)} />
      <div class="switches">
        <Switch title={t('Перевод')} hint={lyrics.translating ? t('Перевожу…') : t('Перевод строк на язык интерфейса')}
          on={lyrics.translateOn} disabled={!hasText} onchange={() => lyrics.toggleTranslate()} />
        {#if lyrics.hasTranslit}
          <Switch title={t('Транслитерация')} on={lyrics.translitOn} onchange={() => lyrics.toggleTranslit()} />
        {/if}
      </div>
      {#if lyrics.data?.source === 'sonar'}<p class="src">{t('Текст добавлен в Sonar')}</p>{/if}
    </section>

    <section class="section" aria-labelledby="{uid}-sync">
      <h3 id="{uid}-sync">{t('Синхронизация')}</h3>
      <SonarSelect label={t('Подсветка текста')} name="sync" value={syncMode} bind:open={syncList.get, syncList.set}
        options={[
          { id: 'lines', label: t('По строкам') },
          { id: 'words', label: t('По словам'), disabled: !lyrics.hasWords, hint: lyrics.hasWords ? undefined : t('У этого текста нет разметки по словам') },
        ]}
        onchange={(v) => lyrics.setMode(v)} />

      <div class="offset-card">
        <OffsetSlider label={t('Смещение')} sliderLabel={t('Смещение текста, мс')} value={offsetMs} disabled={!hasText} onchange={adjust} />
      </div>
    </section>

    <div class="text-actions" role="group" aria-label={t('Действия с текстом')}>
      <button class="line act" disabled={!hasText} onclick={() => { lyricPick.start(); onclose(false) }}>
        <span class="ic"><Icon name="photo" size={16} /></span>
        <span class="name">{t('Карточка со строками')}</span>
      </button>
      <button class="line act search" onclick={() => void lyrics.reload()}
        aria-label={offline.on ? t('Нет сети для поиска текста') : lyrics.checkResult === 'error' ? `${searchLabel} · ${t('Повторить')}` : searchLabel}
        aria-busy={lyrics.checking}
        aria-disabled={!lyrics.canCheck || lyrics.checking || (!!lyrics.checkResult && lyrics.checkResult !== 'error')}>
        <span class="ic" class:spinning={lyrics.checking}><Icon name={lyrics.checkResult && ['found','current','text_updated','sync_updated'].includes(lyrics.checkResult) ? 'check' : 'refresh'} size={16} /></span>
        <span class="name" role="status">{offline.on ? t('Нет сети для поиска текста') : searchLabel}</span>
        {#if lyrics.checkResult === 'error' && !offline.on}<span class="v">{t('Повторить')}</span>{/if}
      </button>
    </div>
  </div>
</div>

<style>
  .looks {
    position: fixed; z-index: 60; visibility: hidden; overflow: hidden;
    display: flex; flex-direction: column;
    border: 1px solid var(--border-strong); border-radius: var(--radius-xl);
    background: color-mix(in srgb, var(--surface-1) 92%, var(--tint));
    color: var(--text); box-shadow: 0 22px 50px -12px rgba(0, 0, 0, 0.7);
    transform-origin: bottom right;
    font-size: calc(13px * var(--fs, 1)); line-height: 1.35;
  }
  .looks.down { transform-origin: top right; }
  /* фокус на самой панели (при открытии) — без рамки: она не кнопка */
  .looks:focus-visible { outline: none; }
  header { display: flex; justify-content: space-between; align-items: center; padding: 8px 10px 6px 16px; flex: none; }
  header h2 { margin: 0; font-size: calc(15px * var(--fs, 1)); font-weight: 700; }
  .scroll {
    display: grid; grid-template-columns: minmax(0, 1fr); padding: 0 12px 8px; overflow-y: auto; overflow-x: hidden;
    min-height: 0; overscroll-behavior: contain; scrollbar-width: thin;
    container-type: inline-size;
  }
  .section { display: grid; grid-template-columns: minmax(0, 1fr); gap: 1px; padding: 5px 0; }
  .section + .section { border-top: 1px solid var(--border); }
  .section h3 { margin: 0 8px 4px; font-size: calc(12px * var(--fs, 1)); font-weight: 600; color: var(--text-2); }
  .sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
  .choices { display: grid; gap: 3px; padding: 3px; border-radius: var(--radius-m); background: var(--plate); }
  .views { grid-template-columns: repeat(3, minmax(0, 1fr)); margin-bottom: 3px; }
  .choices :global(.tab-ind.pill) { border-radius: var(--radius-s); background: var(--text); }
  .choices button {
    display: flex; align-items: center; justify-content: center; gap: 5px;
    min-width: 0; min-height: 32px; padding: 3px 4px; border-radius: var(--radius-s);
    color: var(--text-2); font-weight: 600; font-size: calc(12px * var(--fs, 1));
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease);
  }
  .choices button.on { color: var(--surface-1); }
  .choices button:hover:not(.on) { background: var(--hover); color: var(--text); }
  .choices :global(svg) { flex: none; }
  .views button span { min-width: 0; line-height: 1.2; text-align: center; overflow-wrap: anywhere; }
  @container (max-width: 300px) { .views button { flex-direction: column; } }
  .text-note { margin: 3px 8px; color: var(--text-2); overflow-wrap: anywhere; }
  .square { display: grid; min-width: 30px; min-height: 30px; place-content: center; border-radius: var(--radius-s); color: var(--text-2); }
  .square:hover { background: var(--hover); color: var(--text); }

  .sample { display: grid; grid-template-columns: minmax(0, 1fr); gap: 2px; margin-bottom: 2px; padding: 0 8px; }
  .sample-head { display: flex; min-height: 33px; min-width: 0; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap; }
  .sizes { grid-template-columns: repeat(4, minmax(28px, 1fr)); }
  .sizes button { min-height: 26px; }
  .sample-line {
    min-height: calc(25px * var(--fs, 1)); margin: 0;
    font-weight: 650; line-height: 1.25; color: var(--text-2);
    white-space: nowrap; text-overflow: ellipsis; overflow: hidden;
  }
  .offset-card { padding: 3px 8px; }
  .offset-card :global(.head) { min-height: 28px; padding-left: 0; }
  .offset-card :global(.sq) { background: var(--hover); }
  .offset-card :global(.sq:hover:not(:disabled)) { background: var(--press); }

  /* строка меню: значок (если есть), название, значение справа, шеврон или переключатель — как у SonarSelect */
  .line {
    display: grid; grid-template-columns: minmax(0, 1fr) auto auto; align-items: center; column-gap: var(--sp-2);
    width: 100%; min-height: 36px; padding: 6px 8px 6px 10px; border-radius: var(--radius-s); text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .line:has(> .ic) { grid-template-columns: auto minmax(0, 1fr) auto auto; }
  .line:hover:not(:disabled):not([aria-disabled='true']) { background: var(--hover); }
  .line:disabled, .line[aria-disabled='true'] { opacity: .5; cursor: default; }
  .ic { display: grid; color: var(--text-2); }
  .name { font-weight: 600; min-width: 0; overflow-wrap: anywhere; }
  .v { color: var(--text-2); text-align: right; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
  .chev { display: grid; color: var(--text-3); transition: rotate var(--normal) var(--ease); }
  .video-row[aria-expanded='true'] .chev { rotate: 180deg; }
  .text-actions {
    display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 3px;
    padding-top: 5px; border-top: 1px solid var(--border);
  }
  .text-actions .line { column-gap: 5px; }
  @container (max-width: 260px) { .text-actions { grid-template-columns: minmax(0, 1fr); } }
  .act { min-height: 40px; background: var(--plate); }
  .line.search { grid-template-columns: auto minmax(0, 1fr); }
  .search .v { grid-column: 2; text-align: left; }
  .act .name { font-weight: 500; }
  .search .v { font-size: calc(12px * var(--fs, 1)); }

  .switches { padding: 0 8px 2px; }
  .switches :global(button) { padding-block: 4px; }
  .switches :global(button:disabled) { opacity: .5; }

  /* «Видео»: свои контролы файла и ссылки YouTube (LocalVideoControls, ManualClipLink) — в виде Sonar */
  .video-body { display: grid; gap: var(--sp-3); padding: 10px; border-radius: var(--radius-m); background: var(--plate); overflow-wrap: anywhere; }
  .video-body :global(small) { font-size: calc(12px * var(--fs, 1)); line-height: 1.4; color: var(--text-3); }
  .video-body :global(label) { font-size: calc(13px * var(--fs, 1)); font-weight: 600; color: var(--text); }
  .video-body :global(button) {
    min-height: 30px; padding: 4px 10px; border-radius: var(--radius-s); background: var(--hover);
    font-size: calc(12px * var(--fs, 1)); font-weight: 600; color: var(--text); transition: background var(--fast) var(--ease);
  }
  .video-body :global(button:hover:not(:disabled)) { background: var(--press); }
  .video-body :global(button:disabled) { opacity: .45; cursor: default; }
  .video-body :global(input:is([type='url'], [type='number'])) {
    min-height: 32px; padding: 0 10px; border: 0; border-radius: var(--radius-s); background: var(--hover);
    color: var(--text); font-weight: 400; outline: none;
  }
  .video-body :global(input:is([type='url'], [type='number']):focus-visible) { box-shadow: inset 0 0 0 1px var(--text-3); }
  .video-body :global(input::placeholder) { color: var(--text-3); }
  .video-body :global(input[type='checkbox']) {
    appearance: none; flex: none; position: relative; width: 32px; height: 18px; margin: 0; border-radius: 999px;
    background: var(--surface-3); cursor: pointer; transition: background var(--normal) var(--ease);
  }
  .video-body :global(input[type='checkbox'])::after {
    content: ''; position: absolute; top: 3px; left: 3px; width: 12px; height: 12px; border-radius: 50%;
    background: var(--text-2); transition: transform var(--normal) var(--ease), background var(--normal) var(--ease);
  }
  .video-body :global(input[type='checkbox']:checked) { background: var(--accent); }
  .video-body :global(input[type='checkbox']:checked)::after { transform: translateX(14px); background: var(--accent-ink); }

  .spinning { animation: turn .9s linear infinite; }
  @keyframes turn { to { rotate: 360deg; } }
  @media (prefers-reduced-motion: reduce) { .spinning { animation: none; } }
  :global(.no-motion) .spinning { animation: none; }
  .src { margin: 2px 10px 0; font-size: calc(12px * var(--fs, 1)); color: var(--text-3); }
</style>
