<script lang="ts">
  // В мини-плеере ползунок открывается по клику, в полноэкранном всегда виден.
  import Icon from '../components/Icon.svelte'
  import { player } from './player.svelte'
  import { isMac } from '../lib/desktop-platform'
  import { reducedMotion, slide } from '../lib/motion'
  import { t } from '../lib/i18n.svelte'

  let { inline = false }: { inline?: boolean } = $props()
  let open = $state(false)
  const slider = $props.id()
  const icon = $derived(player.volume === 0 ? 'volumeOff' : 'volume')
  const description = $derived(t('Громкость {n}%', { n: Math.round(player.volume * 100) }))

</script>

<div class="vol" class:inline title={inline ? description : undefined}>
  {#if inline && isMac}
    <button class="ico speaker" aria-label={t('Без звука')} aria-pressed={player.volume === 0}
      title={t('Без звука')} onclick={() => player.toggleMute()}><Icon name={icon} size={20} /></button>
  {:else if inline}
    <span class="speaker"><Icon name={icon} size={20} /></span>
  {:else}
    <button
      class="ico"
      class:open
      aria-label={t('Громкость')}
      aria-expanded={open}
      aria-controls={open ? slider : undefined}
      title={description}
      onclick={() => (open = !open)}
    >
      <Icon name={icon} size={21} />
    </button>
  {/if}
  {#if inline || open}
    <input
      id={slider}
      type="range"
      min="0"
      max="1"
      step="0.01"
      value={player.volume}
      aria-label={t('Громкость')}
      style:--fill="{player.volume * 100}%"
      transition:slide={{ axis: 'x', duration: inline || reducedMotion() ? 0 : 220 }}
      oninput={(e) => player.setVolume(Number(e.currentTarget.value))}
    />
  {/if}
</div>

<style>
  .vol {
    display: flex;
    align-items: center;
    --volume-fill: var(--text);
    --volume-empty: var(--surface-3);
  }
  .vol.inline {
    width: min(200px, 14vw);
    gap: 6px;
    --volume-fill: #fff;
    --volume-empty: rgba(255, 255, 255, 0.22);
  }
  .ico,
  .speaker {
    display: grid;
    place-items: center;
    flex: none;
    color: var(--text-2);
  }
  .ico {
    width: 36px;
    height: 36px;
    border-radius: 999px;
    transition: color var(--fast) var(--ease);
  }
  .ico:hover,
  .ico:focus-visible,
  .ico.open {
    color: var(--text);
  }
  .speaker {
    color: rgba(255, 255, 255, 0.8);
  }
  input {
    width: 88px;
    min-width: 0;
    height: 26px;
    margin: 0 10px 0 4px;
    appearance: none;
    background: transparent;
    border-radius: 4px;
    cursor: pointer;
  }
  .inline input {
    flex: 1;
    margin: 0;
  }
  input::-webkit-slider-runnable-track {
    height: 4px;
    border-radius: 4px;
    background: linear-gradient(to right, var(--volume-fill) var(--fill), var(--volume-empty) var(--fill));
  }
  input::-webkit-slider-thumb {
    appearance: none;
    width: 10px;
    height: 10px;
    margin-top: -3px;
    border-radius: 50%;
    background: var(--volume-fill);
  }
</style>
