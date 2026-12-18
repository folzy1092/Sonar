<script lang="ts">
  import { tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import type { IconName } from '../components/icons'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { toMs } from './core/offset'
  import type { LyricsRefreshOutcome } from './core/types'
  import { lyricPick } from './lyric-pick.svelte'
  import { lyrics, lyricsAnimations, lyricsSizes, lyricsStyles, type LyricsViewMode, type LyricsAnimation, type LyricsStyle } from './lyrics.svelte'

  import LocalVideoControls from '../components/LocalVideoControls.svelte'
  import ManualClipLink from '../components/ManualClipLink.svelte'
  let { x, y, opener, onclose, trackRef }: { trackRef?: string; x: number; y: number; opener: HTMLElement | null; onclose: (restoreFocus?: boolean) => void } = $props()
  let el = $state<HTMLDivElement>()
  let list = $state<'style' | 'motion' | 'sync' | null>(null)
  const views: { id: LyricsViewMode; icon: IconName; label: string; short: string }[] = [
    { id: 'cover', icon: 'eyeClosed', label: 'Только обложка', short: 'Обложка' },
    { id: 'both', icon: 'eye', label: 'Обложка и текст', short: 'Вместе' },
    { id: 'lyrics', icon: 'textLines', label: 'Только текст', short: 'Текст песни' },
  ]
  const sampleSize = { S: 15, M: 17, L: 20, XL: 24 }
  const max = 2000
  const offsetMs = $derived(toMs(lyrics.offset))
  const offsetLabel = $derived(offsetMs === 0 ? t('{ms} мс', {ms: 0}) : `${offsetMs > 0 ? '+' : '−'}${t('{ms} мс', {ms: Math.abs(offsetMs)})}`)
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

  function chooseWithArrow(e: KeyboardEvent & {currentTarget: HTMLElement}) {
    if (!['ArrowDown', 'ArrowUp', 'ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(e.key)) return
    const options = [...e.currentTarget.querySelectorAll<HTMLButtonElement>('[role="radio"]:not(:disabled)')]
    if (!options.length) return
    const current = options.indexOf(document.activeElement as HTMLButtonElement)
    const step = e.key === 'ArrowDown' || e.key === 'ArrowRight' ? 1 : -1
    const index = e.key === 'Home' ? 0 : e.key === 'End' ? options.length - 1 : (current + step + options.length) % options.length
    e.preventDefault(); e.stopPropagation()
    options[index].focus()
    options[index].click()
  }

  function outside(e: PointerEvent) {
    if (el && !el.contains(e.target as Node) && !opener?.contains(e.target as Node)) onclose(false)
  }

  function onKey(e: KeyboardEvent) {
    if (e.key !== 'Escape') return
    e.preventDefault(); e.stopImmediatePropagation()
    if (!list) { onclose(true); return }
    const group = list
    list = null
    void tick().then(() => el?.querySelector<HTMLButtonElement>(`[data-option="${group}"]`)?.focus())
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

{#snippet option(which: 'style' | 'motion' | 'sync', label: string, value: string)}
  <button class="setting" data-option={which} aria-expanded={list === which} onclick={() => list = list === which ? null : which}>
    <span>{label}</span><b>{value}</b><Icon name="chevronRight" size={14} />
  </button>
{/snippet}

{#snippet pick(label: string, checked: boolean, action: () => void, disabled = false)}
  <button class="choice" role="radio" aria-checked={checked} {disabled} onclick={action}>
    {label}
    {#if checked}<Icon name="check" size={16} />{/if}
  </button>
{/snippet}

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
      <details class="clip-panel">
        <summary>{t('Видео')}</summary>
        {#key trackRef}
          <LocalVideoControls {trackRef} />
          <ManualClipLink {trackRef} onplay={() => onclose(false)} />
        {/key}
      </details>
    {/if}
    <div class="sample">
      <span class="sample-line" title={lyrics.data?.lines[lyrics.line]?.text || t('Здесь появится строка песни')}
        style:font-size="calc({sampleSize[lyrics.size]}px * var(--fs, 1))">{lyrics.data?.lines[lyrics.line]?.text || t('Здесь появится строка песни')}</span>
      <button class="square" aria-label={t('Размер текста: меньше')} disabled={lyrics.size === lyricsSizes[0]} onclick={() => stepSize(-1)}><Icon name="minus" size={15} /></button>
      <button class="square" aria-label={t('Размер текста: больше')} disabled={lyrics.size === lyricsSizes.at(-1)} onclick={() => stepSize(1)}><Icon name="plus" size={15} /></button>
    </div>

    {@render option('style', t('Стиль текста'), t(lyricsStyles[lyrics.style]))}
    {#if list === 'style'}<div class="choices" role="radiogroup" tabindex="-1" onkeydown={chooseWithArrow} aria-label={t('Стиль текста')}>
      {#each Object.entries(lyricsStyles) as [id, label] (id)}
        {@render pick(t(label), lyrics.style === id, () => lyrics.setStyle(id as LyricsStyle))}
      {/each}
    </div>{/if}
    {@render option('motion', t('Анимация'), t(lyricsAnimations[lyrics.animation]))}
    {#if list === 'motion'}<div class="choices" role="radiogroup" tabindex="-1" onkeydown={chooseWithArrow} aria-label={t('Анимация')}>
      {#each Object.entries(lyricsAnimations) as [id, label] (id)}
        {@render pick(t(label), lyrics.animation === id, () => lyrics.setAnimation(id as LyricsAnimation))}
      {/each}
    </div>{/if}
    {@render option('sync', t('Синхронизация'), t(syncMode === 'words' ? 'По словам' : 'По строкам'))}
    {#if list === 'sync'}<div class="choices" role="radiogroup" tabindex="-1" onkeydown={chooseWithArrow} aria-label={t('Синхронизация')}>
      {@render pick(t('По строкам'), syncMode === 'lines', () => lyrics.setMode('lines'))}
      {@render pick(t('По словам'), syncMode === 'words', () => lyrics.setMode('words'), !lyrics.hasWords)}
    </div>{/if}

    <div class="offset">
      <span>{t('Смещение')}</span>
      <button class="square" aria-label={t('Смещение: меньше')} disabled={!hasText || offsetMs <= -max} onclick={() => adjust(offsetMs - 10)}><Icon name="minus" size={15} /></button>
      <button class="offset-value" title={t('Сбросить смещение')} aria-label={t('Сбросить смещение')}
        disabled={!hasText || offsetMs === 0} onclick={() => adjust(0)}>{offsetLabel}</button>
      <button class="square" aria-label={t('Смещение: больше')} disabled={!hasText || offsetMs >= max} onclick={() => adjust(offsetMs + 10)}><Icon name="plus" size={15} /></button>
      <input type="range" min={-max} max={max} step="10" value={offsetMs} disabled={!hasText} aria-label={t('Смещение текста, мс')}
        aria-valuetext={offsetLabel} oninput={e => adjust(Number(e.currentTarget.value))}
        onwheel={e => { if (!hasText) return; e.preventDefault(); adjust(offsetMs + (e.deltaY < 0 ? 10 : -10)) }} />
    </div>

    <div class="tools">
      <button class="tool" aria-pressed={lyrics.translateOn} disabled={!hasText} title={t('Перевод строк на язык интерфейса')} onclick={() => lyrics.toggleTranslate()}>
        <Icon name="language" size={15} />{lyrics.translating ? t('Перевожу…') : t(lyrics.translateOn ? 'Без перевода' : 'Перевести')}
      </button>
      <button class="tool" disabled={!hasText} onclick={() => { lyricPick.start(); onclose(false) }}>
        <Icon name="photo" size={15} />{t('Карточка со строками')}
      </button>
      {#if lyrics.hasTranslit}<button class="tool" aria-pressed={lyrics.translitOn} onclick={() => lyrics.toggleTranslit()}>
        <Icon name="letterT" size={15} />{t(lyrics.translitOn ? 'Без транслитерации' : 'Транслитерация')}
      </button>{/if}
    </div>
    <button class="tool search" onclick={() => void lyrics.reload()}
      aria-label={lyrics.checkResult === 'error' ? `${searchLabel} · ${t('Повторить')}` : searchLabel}
      aria-busy={lyrics.checking}
      aria-disabled={!lyrics.canCheck || lyrics.checking || (!!lyrics.checkResult && lyrics.checkResult !== 'error')}>
      <span class:spinning={lyrics.checking}><Icon name={lyrics.checkResult && ['found','current','text_updated','sync_updated'].includes(lyrics.checkResult) ? 'check' : 'refresh'} size={16} /></span>
      <span role="status">{offline.on ? t('Нет сети для поиска текста') : searchLabel}</span>
      {#if lyrics.checkResult === 'error' && !offline.on}<small>{t('Повторить')}</small>{/if}
    </button>
    {#if lyrics.data?.source === 'sonar'}<p class="src">{t('Текст добавлен в Sonar')}</p>{/if}
  </div>
</div>

<style>
  .clip-panel { padding: .5rem; border-block-end: 1px solid currentColor; }
  .clip-panel > summary { cursor: pointer; font-weight: 600; }
  .clip-panel[open] > summary { margin-bottom: .6rem; }
  .looks {
    position: fixed; z-index: 60; visibility: hidden; overflow: hidden;
    display: flex; flex-direction: column; width: min(328px, calc(100vw - 16px));
    border: 1px solid var(--border-strong); border-radius: var(--radius-l);
    background: var(--surface-0-solid);
    color: var(--text); box-shadow: 0 16px 40px #0008;
    font-size: calc(13px * var(--fs, 1)); line-height: 1.35;
  }
  header { display: flex; justify-content: space-between; align-items: center; padding: 5px 8px 5px 13px; flex: none; }
  .scroll { padding: 4px 8px 8px; overflow-y: auto; min-height: 0; overscroll-behavior: contain; }
  .views { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 2px; padding: 3px; border-radius: var(--radius-s); background: var(--plate); container-type: inline-size; }
  .views button { display: flex; align-items: center; justify-content: center; gap: 4px; min-height: 32px; border-radius: var(--radius-s); color: var(--text-2); }
  .views button span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @container (max-width: 240px) { .views button span { display: none; } }
  button[aria-pressed='true'] { background: var(--press); color: var(--text); }
  .sample { display: grid; grid-template-columns: minmax(0,1fr) auto auto; align-items: center; gap: 3px; padding: 8px 0 7px 5px; }
  .sample-line { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-weight: 650; }
  .square { display: grid; min-width: 28px; min-height: 28px; place-content: center; border-radius: var(--radius-s); }
  .setting, .choice, .tool { display: flex; align-items: center; width: 100%; gap: 6px; min-height: 34px; padding: 4px 6px; border-radius: var(--radius-s); text-align: left; }
  .setting span { color: var(--text-2); }
  .setting b { margin-left: auto; text-align: right; overflow-wrap: anywhere; }
  .setting[aria-expanded='true'] :global(svg) { rotate: 90deg; }
  .choices { border-left: 1px solid var(--border-strong); margin: 0 5px 3px; padding-left: 6px; }
  .choice { justify-content: space-between; }
  .choice[aria-checked='true'] { color: var(--text); background: var(--plate); }
  button:hover:not(:disabled):not([aria-disabled='true']) { background: var(--hover); }
  button:disabled, button[aria-disabled='true'] { opacity: .65; cursor: default; }
  .offset { display: grid; align-items: center; grid-template-columns: minmax(0,1fr) auto auto auto; gap: 3px; padding: 5px 6px 6px; color: var(--text-2); }
  .offset-value { color: var(--text); font-variant-numeric: tabular-nums; min-height: 28px; padding: 0 3px; border-radius: var(--radius-s); }
  .offset input { grid-column: 1 / -1; width: 100%; accent-color: var(--accent); }
  .tools { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(126px,100%),1fr)); gap: 3px; padding-top: 5px; border-top: 1px solid var(--border); }
  .search { margin-top: 5px; border-top: 1px solid var(--border); }
  .search span:first-child { display: grid; }
  .search small { margin-left: auto; }
  .spinning { animation: turn .9s linear infinite; }
  @keyframes turn { to { rotate: 360deg; } }
  @media (prefers-reduced-motion: reduce) { .spinning { animation: none; } }
  :global(.no-motion) .spinning { animation: none; }
  .src { margin: 5px 6px; color: var(--text-2); }
</style>
