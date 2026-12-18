<script lang="ts">
  import { tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import type { IconName } from '../components/icons'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { slide } from '../lib/motion'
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
  let { x, y, opener, onclose, trackRef }: { trackRef?: string; x: number; y: number; opener: HTMLElement | null; onclose: (restoreFocus?: boolean) => void } = $props()
  let el = $state<HTMLDivElement>()
  let list = $state<'style' | 'motion' | 'sync' | null>(null)
  const views: { id: LyricsViewMode; icon: IconName; label: string; short: string }[] = [
    { id: 'cover', icon: 'eyeClosed', label: 'Только обложка', short: 'Обложка' },
    { id: 'both', icon: 'eye', label: 'Обложка и текст', short: 'Вместе' },
    { id: 'lyrics', icon: 'textLines', label: 'Только текст', short: 'Текст песни' },
  ]
  const sampleSize = { S: 15, M: 17, L: 20, XL: 24 }
  const offsetMs = $derived(toMs(lyrics.offset))
  const hasText = $derived(lyrics.status === 'ready')
  const syncMode = $derived(lyrics.hasWords && lyrics.mode === 'words' ? 'words' : 'lines')
  const feedback: Record<LyricsRefreshOutcome, string> = {
    found: 'Текст найден', current: 'Текст актуален', text_updated: 'Текст обновлён',
    sync_updated: 'Синхронизация обновлена', missing: 'Текст не найден',
    retained: 'Оставили текущий текст', error: 'Не удалось проверить', superseded: 'Найти текст заново',
  }
  const searchLabel = $derived(lyrics.checking ? t('Ищу текст…') : lyrics.checkResult === 'missing' && hasText ? t('Другой текст не найден') :
    lyrics.checkResult ? t(feedback[lyrics.checkResult]) : t('Найти текст заново'))

  function stepSize(step: number) {
    const n = Math.min(lyricsSizes.length - 1, Math.max(0, lyricsSizes.indexOf(lyrics.size) + step))
    lyrics.setSize(lyricsSizes[n])
  }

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
    if (el && !el.contains(e.target as Node) && !opener?.contains(e.target as Node)) onclose(false)
  }

  function onKey(e: KeyboardEvent) {
    if (e.key !== 'Escape') return
    e.preventDefault(); e.stopImmediatePropagation()
    if (!list) { onclose(true); return }
    const group = list
    list = null
    void tick().then(() => el?.querySelector<HTMLButtonElement>(`[data-select="${group}"]`)?.focus())
  }

  $effect(() => {
    const node = el, px = x, py = y
    if (!node) return
    const viewport = window.visualViewport
    function place() {
      if (!node) return
      const vx = viewport?.offsetLeft ?? 0, vy = viewport?.offsetTop ?? 0
      const vw = viewport?.width ?? innerWidth, vh = viewport?.height ?? innerHeight
      node.style.width = Math.max(0, Math.min(328, vw - 16)) + 'px'
      node.style.maxHeight = Math.max(0, vh - 16) + 'px'
      node.style.left = Math.max(vx + 8, Math.min(px, vx + vw - node.offsetWidth - 8)) + 'px'
      node.style.top = Math.max(vy + 8, Math.min(py, vy + vh - node.offsetHeight - 8)) + 'px'
      node.style.visibility = 'visible'
    }
    const observer = new ResizeObserver(place)
    observer.observe(node)
    window.addEventListener('resize', place)
    viewport?.addEventListener('resize', place)
    viewport?.addEventListener('scroll', place)
    place()
    node.focus({preventScroll:true})
    return () => {
      observer.disconnect()
      window.removeEventListener('resize', place)
      viewport?.removeEventListener('resize', place)
      viewport?.removeEventListener('scroll', place)
    }
  })
</script>

<svelte:window onpointerdowncapture={outside} onkeydowncapture={onKey} />

<div class="looks" bind:this={el} role="dialog" aria-label={t('Вид и текст')} tabindex="-1" oncontextmenu={e => e.preventDefault()}>
  <header>
    <strong>{t('Вид и текст')}</strong>
    <button class="square" title={t('Закрыть')} aria-label={t('Закрыть')} onclick={() => onclose(true)}><Icon name="x" size={18} /></button>
  </header>
  <div class="scroll">
    <div class="views" role="group" aria-label={t('Вид')}>
      {#each views as v (v.id)}
        <button aria-pressed={lyrics.view === v.id} aria-label={t(v.label)} title={t(v.label)} onclick={() => lyrics.setView(v.id)}>
          <Icon name={v.icon} size={16} /><span>{t(v.short)}</span>
        </button>
      {/each}
    </div>

    {#if trackRef}
      <button class="line video-row" aria-expanded={video} aria-controls="lyrics-video" onclick={() => (video = !video)}>
        <span class="ic"><Icon name="video" size={16} /></span>
        <span class="name">{t('Видео')}</span>
        <span class="v">{videoState}</span>
        <span class="chev"><Icon name="chevronDown" size={14} /></span>
      </button>
      {#if video}
        <div class="video-body" id="lyrics-video" transition:slide={{ duration: 200 }}>
          {#key trackRef}
            <LocalVideoControls {trackRef} />
            <ManualClipLink {trackRef} onplay={() => onclose(false)} />
          {/key}
        </div>
      {/if}
    {/if}

    <div class="group">
      <div class="sample">
        <span class="sample-line" title={lyrics.data?.lines[lyrics.line]?.text || t('Здесь появится строка песни')}
          style:font-size="calc({sampleSize[lyrics.size]}px * var(--fs, 1))">{lyrics.data?.lines[lyrics.line]?.text || t('Здесь появится строка песни')}</span>
        <button class="square" aria-label={t('Размер текста: меньше')} disabled={lyrics.size === lyricsSizes[0]} onclick={() => stepSize(-1)}><Icon name="minus" size={15} /></button>
        <button class="square" aria-label={t('Размер текста: больше')} disabled={lyrics.size === lyricsSizes.at(-1)} onclick={() => stepSize(1)}><Icon name="plus" size={15} /></button>
      </div>

      <SonarSelect label={t('Стиль текста')} name="style" value={lyrics.style} bind:open={styleList.get, styleList.set}
        options={Object.entries(lyricsStyles).map(([id, label]) => ({ id: id as LyricsStyle, label: t(label) }))}
        onchange={(v) => lyrics.setStyle(v)} />
      <SonarSelect label={t('Анимация')} name="motion" value={lyrics.animation} bind:open={motionList.get, motionList.set}
        options={Object.entries(lyricsAnimations).map(([id, label]) => ({ id: id as LyricsAnimation, label: t(label) }))}
        onchange={(v) => lyrics.setAnimation(v)} />
      <SonarSelect label={t('Синхронизация')} name="sync" value={syncMode} bind:open={syncList.get, syncList.set}
        options={[
          { id: 'lines', label: t('По строкам') },
          { id: 'words', label: t('По словам'), disabled: !lyrics.hasWords, hint: lyrics.hasWords ? undefined : t('У этого текста нет разметки по словам') },
        ]}
        onchange={(v) => lyrics.setMode(v)} />

      <OffsetSlider label={t('Смещение')} sliderLabel={t('Смещение текста, мс')} value={offsetMs} disabled={!hasText} onchange={adjust} />

      <button class="line" role="switch" aria-checked={lyrics.translateOn} disabled={!hasText} title={t('Перевод строк на язык интерфейса')}
        onclick={() => lyrics.toggleTranslate()}>
        <span class="name">{t('Перевод')}</span>
        {#if lyrics.translating}<span class="v">{t('Перевожу…')}</span>{/if}
        <i class="sw" class:on={lyrics.translateOn} aria-hidden="true"></i>
      </button>
      {#if lyrics.hasTranslit}
        <button class="line" role="switch" aria-checked={lyrics.translitOn} onclick={() => lyrics.toggleTranslit()}>
          <span class="name">{t('Транслитерация')}</span>
          <i class="sw" class:on={lyrics.translitOn} aria-hidden="true"></i>
        </button>
      {/if}
    </div>

    <div class="group actions">
      <button class="line act" disabled={!hasText} onclick={() => { lyricPick.start(); onclose(false) }}>
        <span class="ic"><Icon name="photo" size={16} /></span>
        <span class="name">{t('Карточка со строками')}</span>
      </button>
      <button class="line act search" onclick={() => void lyrics.reload()}
        aria-label={lyrics.checkResult === 'error' ? `${searchLabel} · ${t('Повторить')}` : searchLabel}
        aria-busy={lyrics.checking}
        aria-disabled={!lyrics.canCheck || lyrics.checking || (!!lyrics.checkResult && lyrics.checkResult !== 'error')}>
        <span class="ic" class:spinning={lyrics.checking}><Icon name={lyrics.checkResult && ['found','current','text_updated','sync_updated'].includes(lyrics.checkResult) ? 'check' : 'refresh'} size={16} /></span>
        <span class="name" role="status">{offline.on ? t('Нет сети для поиска текста') : searchLabel}</span>
        {#if lyrics.checkResult === 'error' && !offline.on}<span class="v">{t('Повторить')}</span>{/if}
      </button>
      {#if lyrics.data?.source === 'sonar'}<p class="src">{t('Текст добавлен в Sonar')}</p>{/if}
    </div>
  </div>
</div>

<style>
  .looks {
    position: fixed; z-index: 60; visibility: hidden; overflow: hidden;
    display: flex; flex-direction: column; width: min(328px, calc(100vw - 16px));
    border: 1px solid var(--border-strong); border-radius: var(--radius-l);
    background: var(--surface-0-solid);
    color: var(--text); box-shadow: 0 16px 40px #0008;
    font-size: calc(13px * var(--fs, 1)); line-height: 1.35;
  }
  /* фокус на самой панели (при открытии) — без рамки: она не кнопка */
  .looks:focus-visible { outline: none; }
  header { display: flex; justify-content: space-between; align-items: center; padding: 6px 8px 4px 18px; flex: none; }
  header strong { font-size: calc(14px * var(--fs, 1)); font-weight: 700; }
  .scroll { display: grid; gap: var(--sp-2); padding: 4px 8px 8px; overflow-y: auto; min-height: 0; overscroll-behavior: contain; }
  .group { display: grid; gap: 2px; }
  .views { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 2px; padding: 3px; border-radius: var(--radius-m); background: var(--plate); container-type: inline-size; }
  .views button { display: flex; align-items: center; justify-content: center; gap: 4px; min-height: 32px; padding: 3px 4px; border-radius: var(--radius-s); color: var(--text-2); transition: background var(--fast) var(--ease), color var(--fast) var(--ease); }
  .views :global(svg) { flex: none; }
  /* подпись целиком: не влезла в строку — переносится, а не режется многоточием */
  .views button span { min-width: 0; font-size: calc(12px * var(--fs, 1)); line-height: 1.15; text-align: center; overflow-wrap: anywhere; }
  @container (max-width: 240px) { .views button span { display: none; } }
  .views button:hover:not([aria-pressed='true']) { background: var(--hover); color: var(--text); }
  .views button[aria-pressed='true'] { background: var(--press); color: var(--text); }
  .square { display: grid; min-width: 28px; min-height: 28px; place-content: center; border-radius: var(--radius-s); color: var(--text-2); transition: background var(--fast) var(--ease), color var(--fast) var(--ease); }
  .square:hover:not(:disabled) { background: var(--hover); color: var(--text); }
  .square:disabled { opacity: .4; cursor: default; }
  .sample { display: grid; grid-template-columns: minmax(0,1fr) auto auto; align-items: center; gap: 2px; min-height: 40px; padding: 2px 0 2px 10px; }
  .sample-line { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-weight: 650; }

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
  .video-row { background: var(--plate); }
  .video-row[aria-expanded='true'] .chev { rotate: 180deg; }
  .act .name { font-weight: 500; }
  .search .v { font-size: calc(12px * var(--fs, 1)); }

  /* переключатель — как settings/Switch, только компактнее для меню */
  .sw { position: relative; width: 32px; height: 18px; border-radius: 999px; background: var(--surface-3); transition: background var(--normal) var(--ease); }
  .sw::after { content: ''; position: absolute; top: 3px; left: 3px; width: 12px; height: 12px; border-radius: 50%; background: var(--text-2); transition: transform var(--normal) var(--ease), background var(--normal) var(--ease); }
  .sw.on { background: var(--accent); }
  .sw.on::after { transform: translateX(14px); background: var(--accent-ink); }

  /* «Видео»: свои контролы файла и ссылки YouTube (LocalVideoControls, ManualClipLink) — в виде Sonar */
  .video-body { display: grid; gap: var(--sp-3); margin-top: -4px; padding: 10px; border-radius: var(--radius-m); background: var(--plate); overflow-wrap: anywhere; }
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
