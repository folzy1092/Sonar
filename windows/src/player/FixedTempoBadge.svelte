<script lang="ts">
  import { fixedTempoWave } from './blend/fixed-tempo-wave.svelte'
  import { t } from '../lib/i18n.svelte'
  import Icon from '../components/Icon.svelte'
  let { controlsVisible = true }: { controlsVisible?: boolean } = $props()
  const bpm = $derived(fixedTempoWave.bpm)
</script>

{#if fixedTempoWave.active}
  <span class="badge">
    <span role="status">{bpm == null ? t('В темпе трека') : t('В темпе трека · {bpm} BPM', {bpm: Math.round(bpm)})}</span>
    <button class:hidden={!controlsVisible} inert={!controlsVisible} aria-label={t('Выйти из режима темпа')} title={t('Выйти из режима темпа')} onclick={() => fixedTempoWave.stop()}>
      <Icon name="x" size={14} />
    </button>
  </span>
{/if}

<style>
  .badge { display: inline-flex; gap: 5px; align-items: center; max-width: 100%; padding: 2px 3px 2px 8px; border-radius: var(--radius-s); background: color-mix(in srgb,currentColor 12%,transparent); font-size: calc(12px * var(--fs,1)); }
  button { display: grid; place-items: center; flex: none; width: 25px; height: 25px; border-radius: var(--radius-s); color: inherit; }
  .hidden { visibility: hidden; pointer-events: none; }
  button:hover { background: color-mix(in srgb,currentColor 12%,transparent); }
</style>
