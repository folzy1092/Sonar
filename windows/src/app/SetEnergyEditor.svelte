<script lang="ts">
  import { t } from '../lib/i18n.svelte'
  import { energySeed, type SetEnergy } from '../player/blend/set-builder-energy'
  import { setBuilder } from '../player/blend/set-builder.svelte'

  const labels = $derived([t('Разогрев'), t('Пик'), t('Завершение')])
  const committed = $derived(setBuilder.energy ?? energySeed(setBuilder.curve))
  let drag = $state.raw<SetEnergy | null>(null)
  const shown = $derived(drag ?? committed)
  // 16 px — диаметр бегунка. Вся колонка принимает нажатие.
  const line = $derived(shown.map((value, i) => (50 + i * 100) + ',' + (56 - .48 * value)).join(' '))

  function update(i: number, value: number, commit = false) {
    const next: [number, number, number] = [...committed]
    next[i] = value
    drag = commit ? null : next
    if (commit) setBuilder.adjust(next)
  }
</script>

<div class="levels" role="group" aria-label={t('Кривая энергии')}>
  <svg viewBox="0 0 300 64" preserveAspectRatio="none" aria-hidden="true">
    <path d="M50 8V56 M150 8V56 M250 8V56" stroke="currentColor" opacity=".22" stroke-dasharray="2 3" />
    <polygon points="50,62 {line} 250,62" fill="currentColor" opacity=".08" />
    <polyline points={line} fill="none" stroke="currentColor" stroke-width="2" vector-effect="non-scaling-stroke" />
  </svg>
  {#each labels as label, i}
    <label>
      <input type="range" min="0" max="100" step="5" aria-label={label} aria-orientation="vertical"
        aria-valuetext="{shown[i]}%" value={shown[i]} disabled={setBuilder.validating}
        oninput={e => update(i, e.currentTarget.valueAsNumber)}
        onchange={e => update(i, e.currentTarget.valueAsNumber, true)}
        onpointercancel={() => drag = null} onblur={() => drag = null} />
      <span>{label} <b>{shown[i]}%</b></span>
    </label>
  {/each}
</div>

<style>
  .levels {
    flex: 1 1 270px;
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    position: relative;
    min-width: 0;
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  svg {
    position: absolute;
    top: 0;
    left: 0;
    width: 100%;
    height: 64px;
    color: var(--accent);
    pointer-events: none;
  }
  label {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: var(--sp-1);
    text-align: center;
    min-width: 0;
  }
  span { max-width: 100%; overflow-wrap: anywhere; }
  b { color: var(--text); font-weight: 600; }
  input {
    writing-mode: vertical-lr;
    direction: rtl;
    appearance: none;
    position: relative;
    width: 100%;
    height: 64px;
    margin: 0;
    padding: 0;
    border: 0;
    background: transparent;
    border-radius: var(--radius-m);
    touch-action: none;
    cursor: ns-resize;
  }
  input::-webkit-slider-thumb {
    appearance: none;
    width: 16px;
    height: 16px;
    border-radius: 50%;
    background: var(--accent);
    border: 2px solid var(--surface-2);
  }
  input:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
  input:disabled { cursor: default; opacity: .6; }
</style>
