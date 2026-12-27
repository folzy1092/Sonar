<script lang="ts">
  // «Вкладки в заголовке» (tabs.style = titlebar, COMMUNITY Э2): полоса над карточкой — знак, разделы словами,
  // посередине поиск, справа настройки, аватар и кнопки окна. Пустое место полосы —
  // за него окно таскается (двойной клик — развернуть, это делает сам Tauri). Узкое окно — слова сворачиваются в значки.
  import NavIcon from '../components/NavIcon.svelte'
  import Icon from '../components/Icon.svelte'
  import LogoMark from '../components/LogoMark.svelte'
  import NavCorner from './NavCorner.svelte'
  import WindowControls from './WindowControls.svelte'
  import { router } from './router.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { settings } from '../lib/settings.svelte'
  import { search } from './search.svelte'
  import { comboLabel } from '../lib/hotkeys-core'
  import { indicator } from '../lib/indicator'
  import { t } from '../lib/i18n.svelte'
  import { activeTop, topItems } from './top-nav'
  import { navTip } from '../lib/tip-anchor'

  import { autocompleteSource } from './autocomplete-source.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { searchHistory } from '../lib/search-history.svelte'
  import { offline } from '../lib/offline.svelte'
  import { pop } from '../lib/motion'

  let draft = $state('')
  let expanded = $state(false)
  let field: HTMLInputElement
  let selected = $state(0)
  const recent = $derived(offline.on ? [] : [...new Set(searchHistory.items.map(item => item.query.trim()))]
    .filter(q => q && q !== draft.trim() && q.toLowerCase().includes(draft.trim().toLowerCase())).slice(0, 6))
  const options = $derived.by(() => {
    const term = draft.trim()
    const matches = [term, ...recent]
    if (expanded && term && !offline.on) {
      const prefix = term.toLowerCase()
      for (const candidate of autocompleteSource.candidates) {
        if (matches.length >= 7) break
        if (candidate.length > term.length && candidate.toLowerCase().startsWith(prefix) && !matches.includes(candidate)) matches.push(candidate)
      }
    }
    return matches
  })
  $effect(() => onImportScopeChange(() => { draft = ''; field.blur() }))
  $effect(() => {
    if (!expanded) draft = router.page === 'search' ? search.query : ''
  })
  $effect(() => searchHistory.syncSession())

  function show() {
    selected = 0
    expanded = true
    if (!offline.on) autocompleteSource.ensure()
  }

  function submit(value: string) {
    field.blur()
    draft = value
    search.artistQuery = null
    search.edit(value)
    search.submit()
    settingsPanel.close()
    router.go('search')
    search.focusRequest++
  }

  function keydown(event: KeyboardEvent) {
    if (event.isComposing) return
    if (event.key === 'Escape') field.blur()
    else if (event.key === 'Enter') submit(options[selected] ?? draft)
    else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      selected = (selected + (event.key === 'ArrowDown' ? 1 : -1) + options.length) % options.length
    } else return
    event.preventDefault()
    event.stopPropagation()
  }

  const items = topItems('titlebar')
  const on = $derived(activeTop(router.page, items))
  const keys = $derived(settings.get('hotkeys.quick') ? comboLabel(settings.get('hotkeys.quick')) : [])

  function go(page: (typeof items)[number]['page']) {
    settingsPanel.close()
    router.go(page)
  }
</script>

<header class="rail titlebar" data-tauri-drag-region>
  <button class="logo press" aria-label={t('Главная')} title={t('Главная')} onclick={() => go('home')}>
    <LogoMark size={24} />
  </button>
  <nav class="tabs" aria-label={t('Разделы')} use:indicator={{ key: on, kind: 'pill' }}>
    {#each items as i (i.page)}
      {@const active = on === i.page}
      <button class="tab" class:on={active} aria-current={active ? 'page' : undefined} title={t(i.label)} data-onboard-tip={navTip(i.page)} onclick={() => go(i.page)}>
        <span class="ic"><NavIcon name={i.icon} {active} size={18} /></span>
        <span class="word">{t(i.label)}</span>
      </button>
    {/each}
  </nav>
  <div class="mid" data-tauri-drag-region>
    <div class="find" data-onboard-tip="search">
      <Icon name="search" size={16} />
      <input class="hint" data-music-query bind:this={field} bind:value={draft}
        placeholder={t('Что включить?')} aria-label={t('Поиск')} autocomplete="off"
        role="combobox" aria-expanded={expanded} aria-controls="title-results"
        aria-activedescendant={expanded ? 'title-result-' + selected : undefined}
        onfocus={show} onblur={() => expanded = false} oninput={() => selected = 0} onkeydown={keydown} />
      {#if keys.length && !expanded}<span class="keys">{#each keys as k (k)}<kbd>{k}</kbd>{/each}</span>{/if}
      {#if expanded}
        <div class="results" role="listbox" id="title-results" in:pop={{ y: -5 }}>
          {#each options as value, i}
            {#if i === 1 && recent.length && !draft.trim()}<small>{t('Недавнее')}</small>{/if}
            <button role="option" aria-selected={selected === i} id="title-result-{i}" tabindex="-1"
              onmousedown={e => e.preventDefault()} onclick={() => submit(value)}>
              <Icon name={i && i <= recent.length ? 'clock' : 'search'} size={16} />
              <span>{value || t('Поиск')}</span>
            </button>
          {/each}
        </div>
      {/if}
    </div>
  </div>
  <NavCorner />
  <div class="win"><WindowControls /></div>
</header>

<style>
  .titlebar {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    box-sizing: border-box;
    height: calc(var(--rail-w) - var(--gap));
    margin-top: var(--gap);
    padding: 0 var(--sp-1) 0 var(--sp-3);
    min-width: 0;
  }
  .logo {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 999px;
    flex: none;
  }
  .tabs {
    position: relative;
    display: flex;
    gap: var(--sp-1);
    flex: none;
  }
  .tabs :global(.tab-ind.pill) {
    background: color-mix(in srgb, var(--accent) 16%, var(--plate));
  }
  .tab {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    color: var(--text-2);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-weight: 600;
    transition: color var(--fast) var(--ease);
  }
  .tab:hover,
  .tab.on {
    color: var(--text);
  }
  /* в широком окне — только слова; значок появляется, когда слова прячутся */
  .ic {
    display: none;
  }
  .mid {
    flex: 1;
    min-width: 0;
    display: flex;
    justify-content: center;
    align-self: stretch;
    align-items: center;
  }
  .titlebar:focus-within { position:relative; z-index:12 }
  .find:focus-within { box-shadow:inset 0 0 0 1px var(--border-strong) }
  .results {
    position:absolute; top:calc(100% + 8px); left:0; width:100%; min-width:190px;
    max-height:55vh; overflow:auto; padding:6px; border-radius:18px;
    background:var(--surface-2); border:1px solid var(--border-strong);
    box-shadow:0 12px 36px #0005;
  }
  .results button, .results small { display:flex; align-items:center; gap:10px; padding:9px 12px }
  .results button { width:100%; border-radius:12px; color:var(--text) }
  .results button:hover, .results button[aria-selected=true] { background:var(--hover) }
  .results span { overflow:hidden; white-space:nowrap; text-overflow:ellipsis }
  .find {
    position:relative;
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    width: min(100%, calc(var(--card-w) * 2.4));
    height: var(--ctl-s);
    padding: 0 var(--sp-2) 0 var(--sp-3);
    border-radius: 999px;
    background: var(--plate);
    color: var(--text-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    transition: background var(--fast) var(--ease);
  }
  .find:hover {
    background: var(--hover);
    color: var(--text-2);
  }
  .hint {
    appearance:none;
    padding:0;
    border:0;
    background:transparent;
    color:var(--text);
    font:inherit;
    height:100%;
    user-select:text;
    outline:none;
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: left;
  }
  .keys {
    display: flex;
    gap: var(--sp-1);
  }
  kbd {
    padding: 0 var(--sp-1);
    border-radius: var(--radius-s);
    background: var(--surface-1);
    font: inherit;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .win {
    flex: none;
  }
  /* узкое окно: слова — в значки, поле поиска — короче */
  @media (max-width: 1099px) {
    .word {
      display: none;
    }
    .ic {
      display: block;
    }
    .tab {
      padding: 0 var(--sp-2);
    }
  }
  @media (max-width: 799px) {
    .keys { display:none }
    .find { padding:0 8px }
  }
</style>
