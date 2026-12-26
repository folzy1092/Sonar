<script lang="ts">
  // «Вкладки в заголовке» (tabs.style = titlebar, COMMUNITY Э2): полоса над карточкой — знак, разделы словами,
  // посередине переход к поиску, справа настройки, аватар и кнопки окна. Пустое место полосы —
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
    <button class="find" data-onboard-tip="search" onclick={() => { settingsPanel.close(); router.go('search'); search.focusRequest++ }}>
      <Icon name="search" size={16} />
      <span class="hint">{t('Что включить?')}</span>
      {#if keys.length}<span class="keys">{#each keys as k (k)}<kbd>{k}</kbd>{/each}</span>{/if}
    </button>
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
  .find {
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
    .hint,
    .keys {
      display: none;
    }
    .find {
      width: var(--ctl-s);
      flex: none;
      justify-content: center;
      padding: 0;
    }
  }
</style>
