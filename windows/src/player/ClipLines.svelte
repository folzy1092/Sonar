<script lang="ts">
  // Слова песни в режиме клипа (docs/WINDOWS_CLIP_LYRICS_UI.md): под кадром текущая строка и, если есть место,
  // следующая приглушённая — подача как на iPhone (ios/Sonar/Features/Player/LyricsView.swift: текущая белая и жирная,
  // остальные тусклее). Вид «весь текст» — колонка всех строк с подсветкой текущей.
  // Время — от активного источника: видео (с учётом начала песни в ролике, lib/clips/clip-time.ts) или музыка Sonar,
  // плюс сдвиг текста. Без таймингов строки не угадываем — текст листают руками.
  import { tick } from 'svelte'
  import { lyrics } from '../lyrics/lyrics.svelte'
  import { lyricPick } from '../lyrics/lyric-pick.svelte'
  import { lineSub, secondLine } from './clip-second-line'
  import { findLine } from '../lyrics/core/find'
  import { clips } from '../lib/clips/session.svelte'
  import { lyricSec } from '../lib/clips/clip-time'
  import { player } from './player.svelte'
  import { t } from '../lib/i18n.svelte'

  let { mode = 'lines', rows = 2 }: { mode?: 'lines' | 'full'; rows?: 0 | 1 | 2 } = $props()

  const lines = $derived(lyrics.data?.lines ?? [])
  const synced = $derived(!!lyrics.data?.isSynced)
  let active = $state(-1)
  let list = $state<HTMLElement>()
  let userScrollAt = 0

  // музыка Sonar: её кадры, пока видео не ведёт (загрузка, видео уступило, окно не дало запустить)
  let sonarMs = player.positionMs
  $effect(() => player.onFrame((ms) => { sonarMs = ms }))
  $effect(() => { if (!player.playing) sonarMs = player.positionMs })

  $effect(() => {
    if (!synced) { active = -1; return }
    let raf = 0
    const all = lines
    const frame = (ts: number) => {
      raf = requestAnimationFrame(frame)
      if (document.hidden) return
      const sec = lyricSec({ video: clips.driving, videoSec: clips.video.positionSec(ts), introSec: clips.introSec, sonarSec: sonarMs / 1000 }, lyrics.offset)
      const i = findLine(all, sec, active)
      if (i !== active) active = i
    }
    raf = requestAnimationFrame(frame)
    return () => cancelAnimationFrame(raf)
  })

  // весь текст: текущая строка — в первой трети колонки, если пользователь сам не листал последние 3 с
  $effect(() => {
    const i = active
    if (mode !== 'full' || !list || i < 0 || performance.now() - userScrollAt < 3000) return
    void tick().then(() => {
      const el = list?.querySelector<HTMLElement>(`[data-i="${i}"]`)
      if (el && list) list.scrollTo({ top: Math.max(0, el.offsetTop - list.clientHeight * 0.32), behavior: 'smooth' })
    })
  })

  function seek(time: number) {
    if (!synced) return
    const song = time - lyrics.offset
    if (clips.driving) clips.seekSongSec(song)
    else player.seek(Math.max(0, song * 1000))
  }

  const text = (i: number) => (lines[i]?.text ?? '').trim()
  /** Транслитерация и перевод строки `i` — по настройкам меню текста (как под строкой в LyricsView). */
  const sub = (i: number) => lineSub(lines[i]?.text, lyrics.translitOn ? lyrics.transliteration?.[i] : '', lyrics.translateOn ? lyrics.translation?.[i] : '')
  const cur = $derived(active >= 0 ? text(active) : '')
  // вторая строка кадра: перевод текущей, а нет его — следующая строка песни
  const second = $derived(secondLine(active, active >= 0 ? sub(active) : '', synced ? text(active + 1) : ''))

  /** Выбирают строки для карточки (меню текста): клик отмечает строку, а не перематывает. */
  function rowClick(i: number, time: number) {
    if (!lyricPick.on) return seek(time)
    if (lines[i]?.text) lyricPick.toggle(i)
  }
</script>

{#if mode === 'lines'}
  {#if synced}
    <div class="lines" class:one={rows < 2} aria-live="off">
      {#key active}
        <p class="cur" class:rest={!cur}>{cur || '• • •'}</p>
      {/key}
      {#if rows === 2 && second.text}<p class="next" class:sub={second.sub}>{second.text}</p>{/if}
    </div>
  {:else}
    <!-- текст без таймингов: в поле строк — весь текст, листается руками (и стрелками — поэтому фокус) -->
    <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
    <div class="lines plain" class:one={rows < 2} tabindex="0" role="region" aria-label={t('Текст песни')}>
      {#each lines as l, i (i)}<p>{l.text}{#if sub(i)}<span class="tr">{sub(i)}</span>{/if}</p>{/each}
    </div>
  {/if}
{:else}
  <div class="full" class:picking={lyricPick.on} bind:this={list} onwheel={() => (userScrollAt = performance.now())} role="region" aria-label={t('Текст песни')}>
    {#each lines as l, i (i)}
      {#if synced || (lyricPick.on && l.text)}
        <button type="button" class="row" class:on={synced && i === active} class:past={synced && i < active} class:unsynced={!synced} class:picked={lyricPick.picked.includes(i)}
          aria-pressed={lyricPick.on && l.text ? lyricPick.picked.includes(i) : undefined} data-i={i} onclick={() => rowClick(i, l.time)}
          >{l.text || '• • •'}{#if sub(i)}<span class="tr">{sub(i)}</span>{/if}</button>
      {:else}
        <p class="row">{l.text}{#if sub(i)}<span class="tr">{sub(i)}</span>{/if}</p>
      {/if}
    {/each}
  </div>
{/if}

<style>
  .lines {
    --lc: calc(22px * var(--fs, 1));
    display: flex;
    flex-direction: column;
    align-items: center;
    width: 100%;
    height: calc(var(--lc) * 1.3 * 2);
    overflow: hidden;
    text-align: center;
  }
  .lines.one {
    height: calc(var(--lc) * 1.3);
  }
  .lines p {
    margin: 0;
    max-width: 100%;
    overflow-wrap: anywhere;
  }
  .cur {
    font-size: var(--lc);
    line-height: 1.3;
    font-weight: 750;
    color: #fff;
    /* длинная строка занимает и место следующей; в одну строку — троеточие */
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    overflow: hidden;
    flex: none;
    animation: line-in 0.22s var(--ease);
  }
  .one .cur {
    -webkit-line-clamp: 1;
    line-clamp: 1;
  }
  .cur.rest {
    color: rgba(255, 255, 255, 0.45);
  }
  .next {
    font-size: calc(var(--lc) * 0.78);
    line-height: calc(var(--lc) * 1.3);
    font-weight: 650;
    color: rgba(255, 255, 255, 0.38);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    flex: none;
  }
  .next.sub {
    color: rgba(255, 255, 255, 0.55);
  }
  .plain {
    display: block;
    overflow-y: auto;
    font-size: calc(var(--lc) * 0.78);
    line-height: 1.3;
    color: rgba(255, 255, 255, 0.8);
    scrollbar-width: thin;
  }
  .plain .tr {
    display: block;
    font-size: 0.85em;
    color: rgba(255, 255, 255, 0.5);
  }
  .plain:focus-visible {
    outline: 2px solid rgba(255, 255, 255, 0.5);
    border-radius: 6px;
  }
  .full {
    height: 100%;
    overflow-y: auto;
    padding: 30vh 0;
    box-sizing: border-box;
    scrollbar-width: none;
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
  @keyframes line-in {
    from {
      opacity: 0;
      transform: translateY(4px);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .cur {
      animation: none;
    }
  }
  :global(.no-motion) .cur {
    animation: none;
  }
</style>
