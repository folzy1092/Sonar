<script lang="ts">
  import { focusLayer } from '../lib/focus-layer'
  import SonarSelect from '../components/SonarSelect.svelte'
  import Flag from '../components/Flag.svelte'
  import Icon from '../components/Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { IMPLEMENTED } from '../lib/services'
  import { settings } from '../lib/settings.svelte'
  import { discoveryChoices, genreChoices, languageChoices, waveChoices } from '../lib/wave-controls'
  import { wave, WAVE_MODES } from '../player/my-wave.svelte'
  import { pins } from '../lib/pins.svelte'
  import { pop } from '../lib/motion'

  let active = $state(false)
  let musicTrigger = $state<HTMLButtonElement>()
  let panel = $state<HTMLElement>()
  const picked = $derived(waveChoices(settings.get('wave.discovery'), settings.get('wave.track_language'), settings.get('wave.genre')))
  const selection = $derived(discoveryChoices.find(item => item.id === picked.discovery) ?? discoveryChoices[1])
  const sources = IMPLEMENTED.filter(service => service.caps.search && service.id !== 'local')
  const sourceOptions = $derived([
    { id: 'any' as const, label: t('Любой сервис') },
    ...sources.map(service => ({ id: service.id, label: t(service.name) })),
  ])
  const activeFilters = $derived(!!wave.source || picked.track_language !== 'any' || picked.genre !== 'any')

  function close(focus = true) {
    const trigger = musicTrigger
    active = false
    if (focus) trigger?.focus({ preventScroll: true })
  }

  $effect(() => {
    if (active && panel && musicTrigger) return focusLayer(panel, {
      kind:'popover', anchor:musicTrigger, first:'button[aria-pressed=true]', back:() => close()
    }).destroy
  })

  function place(node: HTMLElement) {
    const anchor = node.parentElement
    if (!anchor) return
    const main = anchor.closest('main')
    const update = () => {
      const row = anchor.getBoundingClientRect()
      const bounds = main?.getBoundingClientRect()
      // DOMRects are viewport pixels. CSS offsets and dimensions are local pixels (including window zoom).
      const scale = row.width / (anchor.offsetWidth || 1) || 1
      const gap = 12 * scale
      const left = Math.max(0, bounds?.left ?? 0) + gap
      const right = Math.min(innerWidth, bounds?.right ?? innerWidth) - gap
      const top = Math.max(0, bounds?.top ?? 0) + gap
      const bottom = Math.min(innerHeight, bounds?.bottom ?? innerHeight) - gap
      const room = Math.max(0, (right - left) / scale)
      const sideRoom = (right - row.right - gap) / scale
      const columnMin = 560 // enough room for both translated groups, not a viewport breakpoint
      const twoColumns = room >= columnMin
      const side = sideRoom >= (twoColumns ? columnMin : Math.min(364, room))
      const width = Math.min(twoColumns ? 624 : 364, room, side ? sideRoom : room)
      const x = side ? row.right + gap : Math.max(left, Math.min(row.left, right - width * scale))
      const below = bottom - row.bottom - gap
      const aboveRoom = row.top - gap - top
      const above = !side && below < 240 * scale && aboveRoom > below
      node.classList.toggle('side', side)
      node.classList.toggle('above', above)
      node.classList.toggle('columns', width >= columnMin)
      node.style.width = `${width}px`
      // Beside the row we can use space above it too: fit the actual content, not a guessed dialog height.
      const contentHeight = Math.min(610, node.scrollHeight + node.offsetHeight - node.clientHeight)
      const y = side ? Math.max(top, Math.min(row.top, bottom - contentHeight * scale)) : row.bottom + gap
      node.style.left = `${(x - row.left) / scale}px`
      node.style.top = above ? 'auto' : `${(y - row.top) / scale}px`
      node.style.maxHeight = `${Math.max(0, Math.min(610, (above ? aboveRoom : bottom - y) / scale))}px`
    }
    update()
    const observer = new ResizeObserver(update)
    observer.observe(anchor)
    // The filter feedback can appear while open. Keep it reachable without moving during listbox animation.
    const footer = node.querySelector('.footer')
    if (footer) observer.observe(footer)
    if (main) {
      observer.observe(main)
      main.addEventListener('scroll', update, { passive: true })
    }
    window.addEventListener('resize', update)
    return { destroy: () => {
      observer.disconnect()
      main?.removeEventListener('scroll', update)
      window.removeEventListener('resize', update)
    } }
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

<button bind:this={musicTrigger} class="trigger press" class:on={active || activeFilters} type="button" aria-haspopup="dialog" aria-expanded={active}
  aria-label={t('Подбор музыки')} title={t('Подбор музыки') + ' · ' + t(selection.title)} onclick={() => active ? close() : active = true}>
  <Icon name="adjustments" size={18} />
</button>
{#if active}
  <div bind:this={panel} class="panel" data-local-menu="wave" role="dialog" aria-label={t('Подбор музыки')} use:place in:panelPop out:panelPop onoutrostart={e => { e.currentTarget.inert = true }} onintrostart={e => { e.currentTarget.inert = false }}>
    <div class="layout">
      <div class="moods">
        <h3>{t('Какое настроение?')}</h3>
        <div class="chips">
          {#each WAVE_MODES as mode (mode.id)}
            <button class="press" type="button" aria-pressed={wave.mode === mode.id} title={t(mode.sub)} onclick={() => void wave.setMode(mode.id, wave.active)}>
              <Icon name={mode.id === 'own' ? 'waveform' : mode.icon} size={16} /><span>{t(mode.title)}</span>
            </button>
          {/each}
        </div>
      </div>
      <div class="preferences">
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
      </div>
      {#if sources.length > 1}
        <div class="source">
          <SonarSelect name="wave-source" label={t('Источник')} value={wave.source ?? 'any'} options={sourceOptions}
            onchange={id => wave.setSource(id === 'any' ? null : id)} />
        </div>
      {/if}
    </div>
    <div class="footer">
      {#if activeFilters}
        <div class="feedback">
          <small>{t('Фильтры сработают при следующем подборе.')}</small>
          <button class="reset" type="button" onclick={reset}>{t('Сбросить фильтры')}</button>
        </div>
      {/if}
      <button class="pin-wave press" type="button" onclick={() => pins.toggle({ ref: 'wave', title: '', cover: null })}>
        <Icon name="pin" size={15} filled={pins.has('wave')} />
        {pins.has('wave') ? t('Открепить от панели') : t('Закрепить Sonar Mix в панели')}
      </button>
    </div>
  </div>
{/if}

<style>
  .trigger { display:grid; place-items:center; width:46px; height:46px; flex:none; border-radius:50%; color:var(--text-2); background:var(--plate); border:1px solid var(--card-line) }
  .trigger:hover,.trigger.on { color:var(--text); background:var(--hover) }
  .panel { position:absolute; top:calc(100% + 10px); left:0; z-index:6; box-sizing:border-box; width:min(364px, calc(100vw - 24px)); max-height:min(480px, 45vh); overflow:auto; overscroll-behavior:contain; transform-origin:top left; background:var(--surface-1, var(--surface-0)); border:1px solid var(--card-line); border-radius:18px; padding:14px; box-shadow:0 12px 32px rgb(0 0 0 / 28%) }
  .panel:global(.above) { top:auto; bottom:calc(100% + 12px); transform-origin:bottom left }
  .layout { display:grid; gap:var(--sp-4); align-items:start }
  .moods,.preferences { min-width:0 }
  .panel:global(.columns) .layout { grid-template-columns:minmax(0,.92fr) minmax(0,1.08fr); grid-template-rows:auto 1fr }
  .panel:global(.columns) .preferences { grid-area:1/2/3/3 }
  .panel:global(.columns) .source { grid-area:2/1/3/2 }
  .source { min-width:0; border-top:1px solid var(--card-line) }
  .footer { margin-top:var(--sp-3); padding-top:var(--sp-1); border-top:1px solid var(--card-line) }
  .panel:global(.columns) .footer { display:flex; gap:var(--sp-2); align-items:center; justify-content:space-between }
  .feedback { display:flex; flex-wrap:wrap; align-items:center; gap:0 var(--sp-2) }
  .preferences fieldset:last-child { margin-bottom:0 }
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
