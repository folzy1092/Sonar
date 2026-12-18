<script lang="ts">
  import { tick } from 'svelte'
  import Flag from '../components/Flag.svelte'
  import Icon from '../components/Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { settings } from '../lib/settings.svelte'
  import { discoveryChoices, genreChoices, languageChoices, waveChoices, WAVE_FILTER_EMPTY } from '../lib/wave-controls'
  import { wave } from '../player/my-wave.svelte'

  let { open = $bindable(false), onOpen }: { open?: boolean; onOpen: () => void } = $props()
  let trigger = $state<HTMLButtonElement>()
  let panel = $state<HTMLElement>()
  const picked = $derived(waveChoices(settings.get('wave.discovery'), settings.get('wave.track_language'), settings.get('wave.genre')))
  const selection = $derived(discoveryChoices.find(item => item.id === picked.discovery) ?? discoveryChoices[1])
  const activeFilters = $derived(picked.track_language !== 'any' || picked.genre !== 'any')
  const noMatches = $derived(wave.error === t(WAVE_FILTER_EMPTY))

  function close(focus = true) {
    open = false
    if (focus) trigger?.focus()
  }

  async function toggle() {
    if (open) { close(); return }
    onOpen()
    open = true
    await tick()
    panel?.querySelector<HTMLButtonElement>('[data-discovery][aria-pressed=true]')?.focus()
  }

  function pointer(event: PointerEvent) {
    if (open && event.target instanceof Node && !trigger?.contains(event.target) && !panel?.contains(event.target)) close(false)
  }
  function keyboard(event: KeyboardEvent) {
    if (open && event.key === 'Escape') { event.preventDefault(); close() }
  }
  function reset() {
    settings.set('wave.track_language', 'any')
    settings.set('wave.genre', 'any')
    close()
  }
</script>

<svelte:window onpointerdown={pointer} onkeydown={keyboard} />
<button bind:this={trigger} class="trigger press" class:on={open || activeFilters} type="button" aria-expanded={open}
  aria-label={t('Новые артисты')} title={t('Новые артисты') + ' · ' + t(selection.title)} onclick={toggle}>
  <Icon name="sparkles" size={18} />
</button>
{#if open}
  <div bind:this={panel} class="panel" role="dialog" aria-label={t('Подбор музыки')}>
    <h3>{t('Подбор музыки')}</h3>
    <fieldset>
      <legend>{t('Сколько нового?')}</legend>
      {#each discoveryChoices as item (item.id)}
        <button data-discovery class="choice" type="button" aria-pressed={picked.discovery === item.id}
          onclick={() => settings.set('wave.discovery', item.id)}>
          <span>{t(item.title)}<small>{t(item.detail)}</small></span>
          {#if picked.discovery === item.id}<Icon name="check" size={16} />{/if}
        </button>
      {/each}
    </fieldset>
    <fieldset>
      <legend>{t('Язык треков')}</legend>
      <div class="chips">
        {#each languageChoices as item (item.id)}
          <button type="button" aria-pressed={picked.track_language === item.id} onclick={() => settings.set('wave.track_language', item.id)}>{#if item.id !== 'any'}<Flag lang={item.id === 'en' ? 'us' : item.id} size={16} />{/if}{t(item.title)}</button>
        {/each}
      </div>
    </fieldset>
    <fieldset>
      <legend>{t('Жанр')}</legend>
      <div class="chips">
        {#each genreChoices as item (item.id)}
          <button type="button" aria-pressed={picked.genre === item.id} onclick={() => settings.set('wave.genre', item.id)}>{t(item.title)}</button>
        {/each}
      </div>
    </fieldset>
    {#if activeFilters}
      <small>{t('Фильтры сработают при следующем подборе.')}</small>
      <button class="reset" type="button" onclick={reset}>{t('Сбросить фильтры')}</button>
    {/if}
  </div>
{/if}
{#if noMatches && activeFilters && !open}
  <div class="notice" role="status">{t(WAVE_FILTER_EMPTY)} <button type="button" onclick={reset}>{t('Сбросить фильтры')}</button></div>
{/if}

<style>
  .trigger { display:grid; place-items:center; width:46px; height:46px; flex:none; border-radius:50%; color:var(--text-2); background:var(--plate); border:1px solid var(--card-line) }
  .trigger:hover,.trigger.on { color:var(--text); background:var(--hover) }
  .panel { position:absolute; top:calc(100% + 10px); left:0; z-index:6; width:min(340px, calc(100vw - 42px)); max-height:min(480px, 55vh); overflow:auto; background:var(--surface-1, var(--surface-0)); border:1px solid var(--card-line); border-radius:18px; padding:14px; box-shadow:0 12px 32px rgb(0 0 0 / 28%) }
  fieldset { display:grid; gap:4px; min-width:0; border:0; padding:0; margin:0 0 10px }
  legend { color:var(--text); font-weight:650; padding:0 0 5px }
  button:not(.trigger) { text-align:left; color:var(--text); border-radius:9px; padding:7px 9px }
  .choice { display:flex; align-items:center; justify-content:space-between; gap:12px; min-height:42px }
  button:not(.trigger):hover, button[aria-pressed=true]:not(.trigger) { background:var(--hover) }
  small { display:block; font-size:12px; color:var(--text-2) }
  h3 { margin:0 0 12px; font-size:1.05rem; color:var(--text) }
  .chips button { display:inline-flex; align-items:center; gap:5px }
  .chips { display:flex; flex-wrap:wrap; gap:4px }
  .notice { position:absolute; top:calc(100% + 4px); left:0; z-index:2; color:var(--text-2); font-size:12px; background:var(--surface-1, var(--surface-0)); border-radius:8px; padding:0 6px }
  .notice button,.reset { color:var(--text); text-decoration:underline }
</style>
