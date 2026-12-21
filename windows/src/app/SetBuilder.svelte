<script lang="ts">
  // Шторка сет-билдера (docs/PACK_2.md §1, player/blend/set-builder.svelte.ts): кривая энергии, прогресс
  // анализа, порядок с темпом и тональностью у каждой строки, «гладкий / есть скачки» и действия.
  // Закрывается кликом мимо, Esc или «Отмена» — как окно подтверждения.
  import { fade } from 'svelte/transition'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import { t, tn } from '../lib/i18n.svelte'
  import { indicator } from '../lib/indicator'
  import { cascade } from '../lib/cascade'
  import { pop } from '../lib/motion'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { deepReason, mySubscription } from '../lib/my-subscription.svelte'
  import { deepLocked } from '../lib/subscription'
  import { camelotName } from '../player/blend/camelot'
  import { SET_CURVES } from '../player/blend/set-builder'
  import { CURVE_TEXT, SET_MAX, setBuilder } from '../player/blend/set-builder.svelte'

  const open = $derived(setBuilder.open)
  const result = $derived(setBuilder.result)
  /** Сведение отключено дистанционно (lib/remote-flags.svelte.ts): «Играть со сведением» неактивна. */
  const blendOff = $derived(remoteFlags.off('blend'))
  const blendLocked = $derived(deepLocked(mySubscription()))
  const blendNote = $props.id()
  const pct = $derived(setBuilder.total ? (setBuilder.done / setBuilder.total) * 100 : 0)

  const summary = $derived.by(() => {
    if (!result) return ''
    if (result.analyzed === 0) return t('Анализа нет ни у одного трека, порядок как был')
    if (result.jumps === 0) return t('Гладкий сет')
    const n = result.jumps
    return t('Есть скачки: {n} {word}', { n, word: tn(n, ['переход', 'перехода', 'переходов']) })
  })

  function onKey(e: KeyboardEvent) {
    if (open && e.key === 'Escape') {
      e.stopPropagation()
      setBuilder.close()
    }
  }
</script>

<svelte:window onkeydowncapture={onKey} />

{#if open}
  <div class="back" transition:fade={{ duration: 200 }} onclick={() => setBuilder.close()} role="presentation"></div>
  <div class="wrap" role="presentation">
    <div class="sheet" role="dialog" aria-modal="true" aria-labelledby="set-title" in:pop={{ y: 14, scale: 0.97, duration: 260 }} out:pop={{ y: 8 }}>
      <header>
        <h2 id="set-title">{t('Сет · {name}', { name: open.name })}</h2>
        <button class="close" aria-label={t('Отмена')} title={t('Отмена')} onclick={() => setBuilder.close()}><Icon name="x" size={16} /></button>
      </header>

      {#if setBuilder.cut > 0}
        <p class="cut">{t('В сет берутся первые {max} треков, ещё {count} не вошли', { max: SET_MAX, count: setBuilder.cut })}</p>
      {/if}
      <span class="label">{t('Кривая энергии')}</span>
      <div class="pills" use:indicator={{ key: setBuilder.curve, kind: 'pill' }}>
        {#each SET_CURVES as c (c)}
          <button class:on={setBuilder.curve === c} onclick={() => (setBuilder.curve = c)}>{t(CURVE_TEXT[c])}</button>
        {/each}
      </div>

      {#if setBuilder.analyzing}
        <div class="progress" in:fade={{ duration: 160 }}>
          <span>{t('Анализирую {done} из {total}', { done: setBuilder.done, total: setBuilder.total })}</span>
          <div class="bar"><i style:width="{pct}%"></i></div>
          <small>{t('Темп, тональность и энергия считаются один раз и запоминаются')}</small>
        </div>
      {:else if result}
        {#key setBuilder.curve}
          <p class="summary" class:rough={result.jumps > 0} in:fade={{ duration: 160 }}>{summary}</p>
        {/key}
        <ol class="rows" use:cascade={setBuilder.curve}>
          {#each setBuilder.rows as row, i (row.track.ref)}
            <li class:jump={row.jump} class:dim={!row.analyzed}>
              <span class="n">{i + 1}</span>
              <Cover url={row.track.cover_url} size={40} />
              <span class="meta">
                <b>{row.track.title}</b>
                <small>{row.track.artist}</small>
              </span>
              {#if row.analyzed}
                <span class="tag" title={t('Темп')}>{Math.round(row.bpm ?? 0)}</span>
                <span class="tag key" title={t('Тональность')}>{camelotName(row.key)}</span>
              {:else}
                <span class="tag none">{t('без анализа')}</span>
              {/if}
              {#if row.jump}<span class="warn" title={t('Скачок по темпу или тональности')} aria-label={t('Скачок по темпу или тональности')}></span>{/if}
            </li>
          {/each}
        </ol>
      {/if}

      {#if blendOff}
        <p id={blendNote} class="cut">{t('Сведение временно отключено. Ваша настройка сохранится.')}</p>
      {:else if blendLocked}
        <p id={blendNote} class="cut lock"><Icon name="lock" size={14} />{deepReason()}</p>
      {/if}
      <footer>
        <button class="btn ghost" onclick={() => setBuilder.close()}>{t('Отмена')}</button>
        <button class="btn ghost" disabled={!result} onclick={() => void setBuilder.save()}>
          <Icon name="addCircle" size={16} />{t('В мои плейлисты')}
        </button>
        <button class="btn main" disabled={!result || blendOff || blendLocked}
          aria-describedby={blendOff || blendLocked ? blendNote : undefined} onclick={() => void setBuilder.play()}>
          <Icon name="vinyl" size={16} />{t('Играть со сведением')}
        </button>
      </footer>
    </div>
  </div>
{/if}

<style>
  .back {
    position: fixed;
    inset: 0;
    z-index: 70;
    background: rgba(0, 0, 0, 0.45);
    backdrop-filter: blur(14px) saturate(1.1);
    -webkit-backdrop-filter: blur(14px) saturate(1.1);
  }
  .wrap {
    position: fixed;
    inset: 0;
    z-index: 71;
    display: grid;
    place-items: center;
    pointer-events: none;
  }
  .sheet {
    pointer-events: auto;
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
    width: min(560px, calc(100vw - 48px));
    max-height: calc(100vh - 96px);
    padding: var(--sp-5);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--surface-2) 94%, transparent);
    border: 1px solid var(--border-strong);
    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.55);
  }
  header {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
  }
  h2 {
    flex: 1;
    margin: 0;
    font-size: calc(var(--fs-sub) * var(--fs, 1));
    font-weight: 700;
    color: var(--text);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .close {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 50%;
    color: var(--text-2);
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease);
  }
  .close:hover {
    background: var(--hover);
    color: var(--text);
  }
  .cut {
    margin: 0 0 var(--sp-3);
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .label {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .pills {
    position: relative;
    display: flex;
    gap: var(--sp-1);
    padding: var(--sp-1);
    border-radius: 999px;
    background: var(--plate);
    align-self: flex-start;
  }
  .pills button {
    position: relative;
    height: var(--ctl-s);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    color: var(--text-2);
    font-weight: 600;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    transition: color var(--fast) var(--ease);
  }
  .pills button.on {
    color: var(--text);
  }
  .progress {
    display: grid;
    gap: var(--sp-2);
    padding: var(--sp-4) 0;
    color: var(--text);
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .progress small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .bar {
    height: 4px;
    border-radius: 2px;
    background: var(--track);
    overflow: hidden;
  }
  .bar i {
    display: block;
    height: 100%;
    background: var(--accent);
    transition: width var(--normal) var(--ease);
  }
  .summary {
    margin: 0;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text-2);
  }
  .summary.rough {
    color: var(--text);
  }
  .rows {
    list-style: none;
    margin: 0;
    padding: 0;
    overflow-y: auto;
    min-height: 0;
    display: grid;
    gap: 2px;
  }
  li {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-1) var(--sp-2);
    border-radius: var(--radius-s);
    transition: background var(--fast) var(--ease);
  }
  li:hover {
    background: var(--hover);
  }
  li.dim {
    opacity: 0.6;
  }
  .n {
    width: 2ch;
    text-align: right;
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: grid;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta b {
    font-weight: 600;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text);
  }
  .meta small {
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .tag {
    min-width: 3.2em;
    padding: 2px var(--sp-2);
    border-radius: 999px;
    background: var(--plate);
    color: var(--text-2);
    text-align: center;
    font-variant-numeric: tabular-nums;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .tag.key {
    color: var(--text);
  }
  .tag.none {
    color: var(--text-3);
  }
  /* скачок — точка у строки, в которую ведёт неровный переход */
  .warn {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--danger);
  }
  .lock { display: flex; align-items: center; gap: var(--sp-2); }
  footer {
    display: flex;
    justify-content: flex-end;
    gap: var(--sp-2);
    padding-top: var(--sp-2);
  }
  .btn {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-2);
    height: var(--ctl-m);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .btn:active:not(:disabled) {
    transform: scale(0.96);
  }
  .btn:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .ghost {
    background: var(--hover);
    color: var(--text);
  }
  .ghost:hover:not(:disabled) {
    background: var(--press);
  }
  .main {
    background: var(--text);
    color: var(--bg, #000);
  }
  @media (prefers-reduced-motion: reduce) {
    .bar i {
      transition: none;
    }
  }
</style>
