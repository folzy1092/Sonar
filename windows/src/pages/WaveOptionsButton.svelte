<script lang="ts">
  import { tick } from 'svelte'
  import Flag from '../components/Flag.svelte'
  import Icon from '../components/Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { IMPLEMENTED } from '../lib/services'
  import { settings } from '../lib/settings.svelte'
  import { discoveryChoices, genreChoices, languageChoices, waveChoices } from '../lib/wave-controls'
  import { wave, WAVE_MODES } from '../player/my-wave.svelte'
  import { pins } from '../lib/pins.svelte'
  import { pop } from '../lib/motion'

  type Menu = 'mood' | 'music'
  let active = $state<Menu | null>(null)
  let moodTrigger = $state<HTMLButtonElement>()
  let musicTrigger = $state<HTMLButtonElement>()
  let panel = $state<HTMLElement>()
  const picked = $derived(waveChoices(settings.get('wave.discovery'), settings.get('wave.track_language'), settings.get('wave.genre')))
  const selection = $derived(discoveryChoices.find(item => item.id === picked.discovery) ?? discoveryChoices[1])
  const sources = IMPLEMENTED.filter(service => service.caps.search && service.id !== 'local')
  const activeFilters = $derived(!!wave.source || picked.track_language !== 'any' || picked.genre !== 'any')

  function close(focus = true) {
    const trigger = active === 'mood' ? moodTrigger : musicTrigger
    active = null
    if (focus) trigger?.focus()
  }

  async function toggle(menu: Menu) {
    if (active === menu) { close(); return }
    active = menu
    await tick()
    if (active === menu) panel?.querySelector<HTMLButtonElement>('button[aria-pressed=true]')?.focus()
  }

  function pointer(event: PointerEvent) {
    if (active && event.target instanceof Node && !moodTrigger?.contains(event.target)
        && !musicTrigger?.contains(event.target) && !panel?.contains(event.target)) close(false)
  }
  function keyboard(event: KeyboardEvent) {
    if (active && event.key === 'Escape') { event.preventDefault(); close() }
  }

  function place(node: HTMLElement) {
    const anchor = node.parentElement
    if (!anchor) return
    const update = () => {
      const rect = anchor.getBoundingClientRect()
      const width = node.offsetWidth
      const side = rect.right + 12 + width + 12 <= window.innerWidth
      const availableBelow = window.innerHeight - (side ? rect.top : rect.bottom + 10) - 12
      const availableAbove = rect.top - 22
      const above = !side && availableBelow < 180 && availableAbove > availableBelow
      node.classList.toggle('side', side)
      node.classList.toggle('above', above)
      node.style.left = `${side ? anchor.clientWidth + 12 : Math.min(0, window.innerWidth - 12 - rect.left - width)}px`
      node.style.maxHeight = `${Math.max(0, Math.min(480, above ? availableAbove : availableBelow))}px`
    }
    update()
    const observer = new ResizeObserver(update)
    observer.observe(anchor)
    window.addEventListener('resize', update)
    return { destroy: () => { observer.disconnect(); window.removeEventListener('resize', update) } }
  }

  function panelPop(node: Element, _params: unknown, opts: { direction?: 'in' | 'out' | 'both' }) {
    return pop(node, { y: node.classList.contains('side') ? 0 : node.classList.contains('above') ? 8 : -8 }, opts)
  }

  function reset() {
    settings.set('wave.track_language', 'any')
    settings.set('wave.genre', 'any')
    wave.setSource(null)
    close()
  }
</script>

<svelte:window onpointerdown={pointer} onkeydown={keyboard} />
<button bind:this={moodTrigger} class="trigger press" class:on={active === 'mood'} type="button" aria-haspopup="dialog" aria-expanded={active === 'mood'}
  aria-label={t('Настроение Sonar Mix')} title={t('Настроение Sonar Mix')} onclick={() => toggle('mood')}>
  <Icon name="adjustments" size={18} />
</button>
<button bind:this={musicTrigger} class="trigger press" class:on={active === 'music' || activeFilters} type="button" aria-haspopup="dialog" aria-expanded={active === 'music'}
  aria-label={t('Подбор музыки')} title={t('Подбор музыки') + ' · ' + t(selection.title)} onclick={() => toggle('music')}>
  <Icon name="sparkles" size={18} />
</button>
{#each active ? [active] : [] as menu (menu)}
  <div bind:this={panel} class="panel" data-local-menu="wave" role="dialog" aria-label={menu === 'mood' ? t('Настроение Sonar Mix') : t('Подбор музыки')} use:place in:panelPop out:panelPop onoutrostart={e => { e.currentTarget.inert = true }} onintrostart={e => { e.currentTarget.inert = false }}>
    {#if menu === 'mood'}
      <h3>{t('Какое настроение?')}</h3>
      <div class="chips">
        {#each WAVE_MODES as mode (mode.id)}
          <button class="press" type="button" aria-pressed={wave.mode === mode.id} title={t(mode.sub)} onclick={() => void wave.setMode(mode.id, wave.active)}>
            <Icon name={mode.id === 'own' ? 'waveform' : mode.icon} size={16} /><span>{t(mode.title)}</span>
          </button>
        {/each}
      </div>
      <button class="pin-wave press" type="button" onclick={() => pins.toggle({ ref: 'wave', title: '', cover: null })}>
        <Icon name="pin" size={15} filled={pins.has('wave')} />
        {pins.has('wave') ? t('Открепить от панели') : t('Закрепить Sonar Mix в панели')}
      </button>
    {:else}
    <h3>{t('Подбор музыки')}</h3>
    <fieldset>
      <legend>{t('Сколько нового?')}</legend>
      {#each discoveryChoices as item (item.id)}
        <button data-discovery class="choice" type="button" aria-pressed={picked.discovery === item.id}
          onclick={() => settings.set('wave.discovery', item.id)}>
          <span>{t(item.title)}<small>{t(item.detail)}</small></span>
        </button>
      {/each}
    </fieldset>
    <fieldset>
      <legend>{t('Язык треков')}</legend>
      <div class="chips">
        {#each languageChoices as item (item.id)}
          <button type="button" aria-pressed={picked.track_language === item.id} onclick={() => settings.set('wave.track_language', item.id)}>{#if item.id !== 'any'}<Flag lang={item.id === 'en' ? 'us' : item.id} size={16} />{/if}<span>{t(item.title)}</span></button>
        {/each}
      </div>
    </fieldset>
    <fieldset>
      <legend>{t('Жанр')}</legend>
      <div class="chips">
        {#each genreChoices as item (item.id)}
          <button type="button" aria-pressed={picked.genre === item.id} onclick={() => settings.set('wave.genre', item.id)}><span>{t(item.title)}</span></button>
        {/each}
      </div>
    </fieldset>
    {#if sources.length > 1}
      <fieldset>
        <legend>{t('Источник')}</legend>
        <div class="chips">
          <button type="button" aria-pressed={!wave.source} onclick={() => wave.setSource(null)}>{t('Любой сервис')}</button>
          {#each sources as service (service.id)}
            <button type="button" aria-pressed={wave.source === service.id} onclick={() => wave.setSource(service.id)}>{t(service.name)}</button>
          {/each}
        </div>
      </fieldset>
    {/if}
    {#if activeFilters}
      <small>{t('Фильтры сработают при следующем подборе.')}</small>
      <button class="reset" type="button" onclick={reset}>{t('Сбросить фильтры')}</button>
    {/if}
    {/if}
  </div>
{/each}

<style>
  .trigger { display:grid; place-items:center; width:46px; height:46px; flex:none; border-radius:50%; color:var(--text-2); background:var(--plate); border:1px solid var(--card-line) }
  .trigger:hover,.trigger.on { color:var(--text); background:var(--hover) }
  .panel { position:absolute; top:calc(100% + 10px); left:0; z-index:6; width:min(350px, calc(100vw - 24px)); max-height:min(480px, 45vh); overflow:auto; transform-origin:top left; background:var(--surface-1, var(--surface-0)); border:1px solid var(--card-line); border-radius:18px; padding:14px; box-shadow:0 12px 32px rgb(0 0 0 / 28%) }
  .panel:global(.side) { top:0 }
  .panel:global(.above) { top:auto; bottom:calc(100% + 10px); transform-origin:bottom left }
  .pin-wave { display:flex; align-items:center; gap:var(--sp-2); margin-top:var(--sp-2) }
  fieldset { display:grid; gap:4px; min-width:0; border:0; padding:0; margin:0 0 10px }
  legend { color:var(--text); font-weight:650; padding:0 0 5px }
  button:not(.trigger) { text-align:left; color:var(--text); border-radius:9px; padding:7px 9px }
  .choice { display:flex; align-items:center; justify-content:space-between; gap:12px }
  button:not(.trigger):hover { background:var(--hover) }
  /* Как плитки «Сведения»: матовая подложка и контрастный выбор без смены размеров. */
  .panel button[aria-pressed] {
    min-height:34px;
    min-width:0;
    max-width:100%;
    border:1px solid transparent;
    background:var(--plate);
    font-size:calc(13px * var(--fs, 1));
    font-weight:600;
    line-height:1.25;
  }
  .panel button[aria-pressed=false]:hover { background:var(--hover) }
  .panel button[aria-pressed=true] { background:var(--text); color:var(--on-text) }
  .panel button[aria-pressed]:focus-visible { outline:2px solid var(--text); outline-offset:2px }
  .panel button.choice { min-height:42px }
  .panel button[aria-pressed] > span { min-width:0; overflow-wrap:anywhere }
  small { display:block; font-size:calc(12px * var(--fs, 1)); color:var(--text-2) }
  .choice[aria-pressed=true] small { color:inherit; opacity:.82 }
  h3 { margin:0 0 12px; font-size:1.05rem; color:var(--text) }
  .chips button { display:inline-flex; align-items:center; gap:5px }
  .chips { display:flex; flex-wrap:wrap; gap:6px }
  @media (forced-colors: active) {
    .panel button[aria-pressed] { border-color:ButtonText }
    .panel button[aria-pressed=true] {
      forced-color-adjust:none;
      background:Highlight;
      border-color:Highlight;
      color:HighlightText;
    }
  }
  .reset { color:var(--text); text-decoration:underline }
</style>
