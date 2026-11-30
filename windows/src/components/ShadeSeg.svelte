<script lang="ts">
  // «Чаще · Средне · Реже · Нет» для оттенка вкуса или одного артиста в нём (docs/TASTE_AUTO.md §2.2). «Средне» —
  // уровня нет, «Нет» = `never`. `value = null` — у артистов оттенка разные уровни: ни одна кнопка не выбрана.
  import { indicator } from '../lib/indicator'
  import { SHADE_LEVELS, type ShadeLevel } from '../lib/taste-shades'
  import { t } from '../lib/i18n.svelte'

  let { value, label, onpick }: { value: ShadeLevel | null; label: string; onpick: (level: ShadeLevel) => void } = $props()

  const LABEL: Record<ShadeLevel, string> = { more: 'вкус::Чаще', mid: 'вкус::Средне', less: 'вкус::Реже', never: 'вкус::Нет' }
</script>

<div class="seg" role="group" aria-label={label} use:indicator={{ key: value, kind: 'pill' }}>
  {#each SHADE_LEVELS as l (l)}
    <button type="button" class:on={value === l} class:never={l === 'never'} aria-pressed={value === l} onclick={() => onpick(l)}>
      {t(LABEL[l])}
    </button>
  {/each}
</div>

<style>
  .seg {
    position: relative;
    display: inline-flex;
    gap: 2px;
    padding: 3px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
  }
  .seg :global(.tab-ind.pill) {
    border-radius: 999px;
    background: color-mix(in srgb, var(--text) 14%, transparent);
  }
  button {
    position: relative;
    z-index: 1;
    height: calc(var(--ctl-s) - 8px);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    white-space: nowrap;
    transition: color var(--fast) var(--ease);
  }
  button:hover {
    color: var(--text);
  }
  button.on {
    color: var(--text);
  }
  button.never.on {
    color: var(--danger, #ff6b6b);
  }
</style>
