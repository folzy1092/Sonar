<script lang="ts">
  // Смещение текста (docs/WINDOWS_CLIP_LYRICS_UI.md P1): название и значение в мс (клик — сброс в ноль),
  // ниже «−», тонкая дорожка с отметкой нуля и компактный бегунок, «+». Бегунок — role="slider": стрелки по
  // 10 мс, с Shift и PageUp/PageDown по 100, Home/End — края; тянуть мышью, клик по дорожке — туда,
  // колесо — шаг, двойной клик — ноль. Логика шагов — offset-slider.ts.
  import Icon from './Icon.svelte'
  import { lang, t } from '../lib/i18n.svelte'
  import { fromRatio, LYRICS_OFFSET, nudge, offsetKey, ratioOf, signedMs, type OffsetRange } from './offset-slider'

  interface Props {
    /** Текущее смещение, мс. */
    value: number
    label: string
    /** Подпись бегунка для чтения с экрана. */
    sliderLabel: string
    range?: OffsetRange
    disabled?: boolean
    onchange: (ms: number) => void
  }
  let { value, label, sliderLabel, range = LYRICS_OFFSET, disabled = false, onchange }: Props = $props()

  let track: HTMLDivElement | undefined = $state()
  let thumb: HTMLSpanElement | undefined = $state()
  let dragging = $state(false)

  const text = $derived(signedMs(value, (n) => t('{ms} мс', { ms: n }), lang()))
  const pos = $derived(ratioOf(value, range) * 100)

  function set(ms: number) {
    if (!disabled && ms !== value) onchange(ms)
  }

  function at(e: PointerEvent) {
    if (!track) return
    const r = track.getBoundingClientRect()
    set(fromRatio((e.clientX - r.left) / Math.max(1, r.width), range))
  }

  function down(e: PointerEvent) {
    if (disabled || e.button !== 0 || !track) return
    e.preventDefault()
    thumb?.focus()
    dragging = true
    track.setPointerCapture(e.pointerId)
    at(e)
  }

  function key(e: KeyboardEvent) {
    if (disabled) return
    const next = offsetKey(e.key, e.shiftKey, value, range)
    if (next == null) return
    e.preventDefault()
    e.stopPropagation()
    set(next)
  }
</script>

<div class="offset" class:disabled>
  <div class="head">
    <span class="name">{label}</span>
    <button
      type="button"
      class="val"
      title={t('Сбросить смещение')}
      aria-label="{t('Сбросить смещение')} · {text}"
      disabled={disabled || value === 0}
      onclick={() => set(0)}
    >
      <span>{text}</span>
      {#if value !== 0}<Icon name="refresh" size={13} />{/if}
    </button>
  </div>
  <div class="line">
    <button
      type="button"
      class="sq"
      aria-label={t('Смещение: меньше')}
      disabled={disabled || value <= range.min}
      onclick={() => set(nudge(value, -range.step, range))}><Icon name="minus" size={15} /></button
    >
    <!-- svelte-ignore a11y_no_static_element_interactions -->
    <div
      class="track"
      class:dragging
      bind:this={track}
      onpointerdown={down}
      onpointermove={(e) => dragging && at(e)}
      onpointerup={() => (dragging = false)}
      onpointercancel={() => (dragging = false)}
      onlostpointercapture={() => (dragging = false)}
      ondblclick={() => set(0)}
      onwheel={(e) => {
        if (disabled) return
        e.preventDefault()
        set(nudge(value, e.deltaY < 0 ? range.step : -range.step, range))
      }}
    >
      <span class="rail"></span>
      <span class="zero" style:left="{ratioOf(0, range) * 100}%"></span>
      <span class="fill" style:left="{Math.min(pos, 50)}%" style:width="{Math.abs(pos - 50)}%"></span>
      <span
        bind:this={thumb}
        class="thumb"
        style:left="{pos}%"
        role="slider"
        tabindex={disabled ? -1 : 0}
        aria-label={sliderLabel}
        aria-valuemin={range.min}
        aria-valuemax={range.max}
        aria-valuenow={value}
        aria-valuetext={text}
        aria-disabled={disabled || undefined}
        onkeydown={key}
      ></span>
    </div>
    <button
      type="button"
      class="sq"
      aria-label={t('Смещение: больше')}
      disabled={disabled || value >= range.max}
      onclick={() => set(nudge(value, range.step, range))}><Icon name="plus" size={15} /></button
    >
  </div>
</div>

<style>
  .offset {
    display: grid;
    gap: 2px;
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-2);
    min-height: 32px;
    padding-left: 10px;
  }
  .name {
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
  }
  .val {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-height: 28px;
    padding: 0 8px;
    border-radius: var(--radius-s);
    font-size: calc(13px * var(--fs, 1));
    color: var(--text);
    font-variant-numeric: tabular-nums;
    transition: background var(--fast) var(--ease);
  }
  .val :global(svg) {
    color: var(--text-3);
  }
  .val:hover:not(:disabled) {
    background: var(--hover);
  }
  .val:disabled {
    cursor: default;
    color: var(--text-2);
  }
  .line {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr) auto;
    align-items: center;
    gap: var(--sp-1);
  }
  .sq {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: var(--radius-s);
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .sq:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .sq:active:not(:disabled) {
    background: var(--press);
  }
  .sq:disabled {
    opacity: 0.4;
    cursor: default;
  }
  /* высокая зона попадания, сама дорожка — 2 px */
  .track {
    position: relative;
    height: 24px;
    margin: 0 8px;
    cursor: pointer;
    touch-action: none;
  }
  .disabled .track {
    cursor: default;
    opacity: 0.45;
  }
  .rail,
  .fill {
    position: absolute;
    top: 50%;
    height: 2px;
    margin-top: -1px;
    border-radius: 1px;
  }
  .rail {
    left: 0;
    right: 0;
    background: color-mix(in srgb, var(--text) 16%, transparent);
  }
  .fill {
    background: var(--accent);
  }
  .zero {
    position: absolute;
    top: 50%;
    width: 2px;
    height: 10px;
    margin: -5px 0 0 -1px;
    border-radius: 1px;
    background: var(--text-3);
  }
  .thumb {
    position: absolute;
    top: 50%;
    width: 12px;
    height: 12px;
    margin: -6px 0 0 -6px;
    border-radius: 50%;
    background: var(--accent);
    box-shadow: 0 0 0 0 var(--hover);
    transition: box-shadow var(--fast) var(--ease);
  }
  .track:hover .thumb,
  .dragging .thumb {
    box-shadow: 0 0 0 5px var(--hover);
  }
  .disabled .track:hover .thumb {
    box-shadow: none;
  }
  .thumb:focus-visible {
    outline: 2px solid var(--text);
    outline-offset: 2px;
  }
</style>
