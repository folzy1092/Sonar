<script lang="ts">
  import { USER_SCROLL_PAUSE } from "../lyrics/core/follow"
  // Слова в режиме клипа: предыдущая / текущая / следующая, если есть место. Колесо и стрелки листают строки
  // без перемотки записи. «Продолжить» возвращает привязку к времени. В виде «весь текст» — отдельная колонка.
  // Время — от активного источника: видео (с учётом начала песни в ролике, lib/clips/clip-time.ts) или музыка Sonar,
  // плюс сдвиг текста. Без таймингов строки не угадываем — текст листают руками.
  import { tick } from 'svelte'
  import { reducedMotion } from '../lib/motion'
  import { lyrics } from '../lyrics/lyrics.svelte'
  import { lyricPick } from '../lyrics/lyric-pick.svelte'
  import { lineSub, secondLine } from './clip-second-line'
  import type { ClipRows } from './clip-layout'
  import { findLine } from '../lyrics/core/find'
  import { clips } from '../lib/clips/session.svelte'
  import { lyricSec } from '../lib/clips/clip-time'
  import { player } from './player.svelte'
  import { t } from '../lib/i18n.svelte'

  let { trackRef, mode = 'lines', rows = 3 }: { trackRef: string; mode?: 'lines' | 'full'; rows?: ClipRows } = $props()

  const current = $derived(lyrics.ref === trackRef && lyrics.status === 'ready' ? lyrics.data : null)
  const lines = $derived(current?.lines ?? [])
  const synced = $derived(!!current?.isSynced)
  const drivesTrack = () => clips.driving && clips.view.kind === 'video' && clips.view.ref === trackRef
  let active = $state(-1)
  let list = $state<HTMLElement>()
  let linesRegion = $state<HTMLElement>()
  let preview = $state<{ ref: string | null; index: number } | null>(null)
  const browsing = $derived(preview !== null && preview.ref === lyrics.ref)
  const first = $derived(Math.max(0, lines.length - rows))
  const index = $derived(synced
    ? (browsing && preview ? Math.min(preview.index, lines.length - 1) : active)
    : (preview ? Math.min(preview.index, first) : 0))
  let reading = $state(false)
  let resumeTimer: ReturnType<typeof setTimeout> | undefined
  $effect(() => () => clearTimeout(resumeTimer))
  function read() {
    clearTimeout(resumeTimer)
    resumeTimer = setTimeout(() => { reading = false }, USER_SCROLL_PAUSE)
    if (reading || !synced || !list) return
    reading = true
    // Оборвать уже начатую плавную прокрутку при первом ручном движении.
    list.scrollTo({ top: list.scrollTop, behavior: 'instant' })
  }


  // музыка Sonar: её кадры, пока видео не ведёт (загрузка, видео уступило, окно не дало запустить)
  let sonarMs = player.positionMs
  $effect(() => player.onFrame((ms) => { if (player.current?.ref === trackRef) sonarMs = ms }))
  $effect(() => { if (!player.playing && player.current?.ref === trackRef) sonarMs = player.positionMs })

  $effect(() => {
    if (!synced) { active = -1; return }
    let raf = 0
    const all = lines
    const frame = (ts: number) => {
      raf = requestAnimationFrame(frame)
      if (document.hidden) return
      if (player.current?.ref !== trackRef || lyrics.ref !== trackRef) return
      const video = drivesTrack()
      const sec = lyricSec({ video, videoSec: video ? clips.video.positionSec(ts) : 0, introSec: clips.introSec, sonarSec: sonarMs / 1000 }, lyrics.offset)
      const i = findLine(all, sec, active)
      if (i !== active) active = i
    }
    raf = requestAnimationFrame(frame)
    return () => cancelAnimationFrame(raf)
  })

  // Весь текст. Подсветка работает и во время чтения, положение возвращаем явно.
  $effect(() => {
    const i = active
    if (mode !== 'full' || !list || !synced || reading || lyricPick.on) return
    void tick().then(() => {
      if (i !== active || reading || lyricPick.on) return
      const el = list?.querySelector<HTMLElement>(`[data-i="${i}"]`)
      list?.scrollTo({ top: el ? Math.max(0, el.offsetTop - list.clientHeight * 0.32) : 0,
        behavior: reducedMotion() ? 'instant' : 'smooth' })
    })
  })

  function seek(time: number) {
    if (!synced || player.current?.ref !== trackRef || lyrics.ref !== trackRef) return
    const song = time - lyrics.offset
    if (drivesTrack()) clips.seekSongSec(song)
    else player.seek(Math.max(0, song * 1000))
  }

  const text = (i: number) => (lines[i]?.text ?? '').trim()
  /** Транслитерация и перевод строки `i` — по настройкам меню текста (как под строкой в LyricsView). */
  const sub = (i: number) => lineSub(lines[i]?.text, lyrics.translitOn ? lyrics.transliteration?.[i] : '', lyrics.translateOn ? lyrics.translation?.[i] : '')
  const cur = $derived(index >= 0 ? text(index) : '')
  const curSub = $derived(index >= 0 ? sub(index) : '')
  // При двух строках перевод по-прежнему важнее следующей строки, при трёх он помещается рядом с текущей.
  const second = $derived(secondLine(index, rows === 2 ? curSub : '', synced ? text(index + 1) : ''))
  let wheelCarry = 0

  $effect(() => {
    if (preview && preview.ref !== lyrics.ref) preview = null
  })

  type LinePosition = { index: number; ref: string | null; manual: boolean }
  function changeLines(node: HTMLElement, previous: LinePosition) {
    let motion: Animation | undefined
    let last = 0
    return {
      update(next: LinePosition) {
        const now = performance.now()
        motion?.cancel()
        if (previous.ref === next.ref && previous.index >= 0 && next.index === previous.index + 1 &&
            !previous.manual && !next.manual && now - last >= 160 && !reducedMotion()) {
          motion = node.animate([{ opacity: .48, transform: 'translateY(3px)' }, { opacity: 1, transform: 'none' }],
            { duration: 150, easing: 'ease-out' })
        }
        last = now
        previous = next
      },
      destroy() { motion?.cancel() },
    }
  }

  function browse(step: number) {
    if (!lines.length) return
    const last = synced ? lines.length - 1 : first
    const i = Math.max(0, Math.min(last, index + step))
    if (i !== index) preview = { ref: lyrics.ref, index: i }
  }
  function wheel(e: WheelEvent) {
    if (e.ctrlKey || e.metaKey || Math.abs(e.deltaY) <= Math.abs(e.deltaX)) return
    e.preventDefault()
    if (Math.sign(wheelCarry) !== Math.sign(e.deltaY)) wheelCarry = 0
    wheelCarry += e.deltaY * (e.deltaMode === 1 ? 18 : e.deltaMode === 2 ? 48 : 1)
    if (Math.abs(wheelCarry) < 48) return
    browse(Math.sign(wheelCarry))
    wheelCarry = 0
  }
  function browseWheel(node: HTMLElement) {
    node.addEventListener('wheel', wheel, { passive: false })
    return { destroy: () => node.removeEventListener('wheel', wheel) }
  }
  function lineKeys(e: KeyboardEvent) {
    if (e.target !== e.currentTarget || e.ctrlKey || e.altKey || e.metaKey || e.shiftKey) return
    if (e.key !== 'ArrowUp' && e.key !== 'ArrowDown') return
    e.preventDefault()
    e.stopPropagation()
    browse(e.key === 'ArrowUp' ? -1 : 1)
  }
  function follow() {
    preview = null
    wheelCarry = 0
    linesRegion?.focus({ preventScroll: true })
  }

  /** Выбирают строки для карточки (меню текста): клик отмечает строку, а не перематывает. */
  function rowClick(i: number, time: number) {
    if (!lyricPick.on) { reading = false; return seek(time) }
    if (text(i)) lyricPick.toggle(i)
  }
  function onContext(e: MouseEvent) {
    const row = (e.target as Element | null)?.closest?.('[data-i]')
    const i = row ? Number(row.getAttribute('data-i')) : NaN
    lyricPick.hint = Number.isInteger(i) && text(i) ? i : null
  }
</script>

{#if mode === 'lines'}
  {#if synced}
    <div class="line-group" class:browsing>
      <!-- Самостоятельно прокручиваемая область: фокус нужен для стрелок без мыши. -->
      <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
      <div class="lines" class:three={rows === 3} bind:this={linesRegion} tabindex="0"
        role="region" aria-live="off" aria-label={t('Текст песни')} aria-keyshortcuts="ArrowUp ArrowDown" use:browseWheel onkeydown={lineKeys}>
        <div class="line-set" use:changeLines={{ index, ref: lyrics.ref, manual: browsing }}>
        {#if rows === 3}<p class="adjacent prev" title={text(index - 1)}>{text(index - 1)}</p>{/if}
          <p class="cur" class:rest={!cur} aria-current={!browsing && cur ? 'true' : undefined} title={rows === 3 && curSub ? `${cur} · ${curSub}` : cur}>
            {cur || '• • •'}{#if rows === 3 && curSub}<span class="inline-sub"> · {curSub}</span>{/if}
          </p>
        {#if rows >= 2}<p class="adjacent next" class:sub={second.sub} title={second.text}>{second.text}</p>{/if}
        </div>
      </div>
      {#if browsing}<button class="follow press" type="button" data-local-menu="clip-follow" onclick={follow}>{t('Продолжить')}</button>{/if}
    </div>
  {:else}
    <!-- Без таймингов листаем вручную целыми строками, ничего не подсвечиваем как «поётся сейчас». -->
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
    <div class="lines plain" class:three={rows === 3} tabindex="0" role="region" aria-label={t('Текст песни')}
      aria-keyshortcuts="ArrowUp ArrowDown" use:browseWheel onkeydown={lineKeys}>
      <div class="line-set">
        {#each lines.slice(index, index + rows) as l, i (index + i)}
          {@const tr = sub(index + i)}
          <p class="adjacent" title={tr ? l.text + ' · ' + tr : l.text}>
            {l.text}{#if tr}<span class="inline-sub"> · {tr}</span>{/if}
          </p>
        {/each}
      </div>
    </div>
  {/if}
{:else}
  <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
  <div class="full" class:picking={lyricPick.on} bind:this={list} tabindex="0"
    data-lyric-card-selection-keys={lyricPick.on ? "" : undefined}
    onwheel={read} ontouchmove={read} oncontextmenu={onContext}
    onkeydown={e => { if (['ArrowDown', 'ArrowUp', 'PageUp', 'PageDown', 'Home', 'End', 'Tab'].includes(e.key)) read() }}
    role="region" aria-label={t('Текст песни')}>
    {#each lines as l, i (i)}
      {#if synced || (lyricPick.on && text(i))}
        <button type="button" class="row" class:on={synced && i === active} class:past={synced && i < active} class:unsynced={!synced} class:picked={lyricPick.picked.includes(i)}
          aria-pressed={lyricPick.on && text(i) ? lyricPick.picked.includes(i) : undefined} aria-current={synced && i === active ? 'true' : undefined} data-i={i} onclick={() => rowClick(i, l.time)}
          >{l.text || '• • •'}{#if sub(i)}<span class="tr">{sub(i)}</span>{/if}</button>
      {:else}
        <p class="row" data-i={i}>{l.text}{#if sub(i)}<span class="tr">{sub(i)}</span>{/if}</p>
      {/if}
    {/each}
  </div>
{/if}

<style>
  .line-group { display: grid; grid-template-columns: minmax(0, 1fr); align-items: center; width: 100%; height: 100%; }
  .line-group.browsing { grid-template-columns: minmax(0, 1fr) auto; gap: var(--sp-2); }
  .follow { padding: 5px 10px; border-radius: var(--radius-m); background: var(--plate); font-weight: 650; }
  .follow:hover { background: var(--hover); }
  .lines {
    --lc: calc(22px * var(--fs, 1));
    --line-main: calc(var(--lc) * 1.3);
    --line-near: calc(var(--lc) * .78 * 1.3);
    display: grid;
    align-content: center;
    width: 100%;
    height: 100%;
    min-width: 0;
    overflow: hidden;
    text-align: center;
  }
  .line-set { display: grid; width: 100%; min-width: 0; }
  .lines p {
    margin: 0;
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    line-height: var(--line-main);
  }
  .cur {
    font-size: var(--lc);
    font-weight: 750;
    color: #fff;
  }
  .cur.rest { color: rgba(255,255,255,.55); }
  .browsing .cur:not(.rest) { color: rgba(255,255,255,.82); font-weight: 700; }
  .three .adjacent { min-height: var(--line-near); line-height: var(--line-near); }
  .plain.three .adjacent:nth-child(2) { line-height: var(--line-main); }
  .lines:focus-visible, .full:focus-visible { outline: 2px solid rgba(255,255,255,.58); outline-offset: -2px; border-radius: var(--radius-s); }
  .inline-sub { font-size: .78em; color: rgba(255,255,255,.68); }
  .adjacent {
    font-size: calc(var(--lc) * .78);
    font-weight: 600;
    color: rgba(255,255,255,.64);
  }
  .adjacent.sub { color: rgba(255,255,255,.75); }
  .plain .adjacent { color: rgba(255,255,255,.87); }
  .full {
    height: 100%;
    overflow-y: auto;
    padding: 30vh 0;
    box-sizing: border-box;
    scrollbar-width: none;
    overscroll-behavior: contain;
    mask-image: linear-gradient(to bottom, transparent, #000 12%, #000 88%, transparent);
  }
  .row {
    display: block;
    width: 100%;
    margin: 0;
    padding: 6px 0;
    text-align: left;
    font-size: calc(24px * var(--fs, 1));
    line-height: 1.3;
    font-weight: 750;
    color: rgba(255, 255, 255, 0.38);
    transition: color var(--fast) var(--ease);
    overflow-wrap: anywhere;
  }
  button.row:hover {
    color: rgba(255, 255, 255, 0.7);
  }
  .row.on {
    color: #fff;
  }
  .tr {
    display: block;
    margin-top: 2px;
    font-size: 0.7em;
    font-weight: 600;
    color: rgba(255, 255, 255, 0.5);
  }
  /* выбор строк для карточки: отмеченные заметны, как в LyricsView */
  .picking .row {
    cursor: pointer;
  }
  .row.picked,
  button.row.picked {
    color: #fff;
    background: rgba(255, 255, 255, 0.12);
    border-radius: 8px;
  }
  p.row,
  button.row.unsynced {
    color: rgba(255, 255, 255, 0.8);
    font-weight: 600;
  }
</style>
