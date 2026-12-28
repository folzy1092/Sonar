<script lang="ts">
  // «Вкладки в заголовке» (tabs.style = titlebar, COMMUNITY Э2): полоса над карточкой — знак, разделы словами,
  // посередине поиск, справа настройки, аватар и кнопки окна. Пустое место полосы —
  // за него окно таскается (двойной клик — развернуть, это делает сам Tauri). Узкое окно — слова сворачиваются в значки.
  import NavIcon from '../components/NavIcon.svelte'
  import LogoMark from '../components/LogoMark.svelte'
  import NavCorner from './NavCorner.svelte'
  import WindowControls from './WindowControls.svelte'
  import { router } from './router.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import MusicQuery from './MusicQuery.svelte'
  import { indicator } from '../lib/indicator'
  import { t } from '../lib/i18n.svelte'
  import { activeTop, topItems } from './top-nav'
  import { navTip } from '../lib/tip-anchor'

  const items = topItems('titlebar')
  const on = $derived(activeTop(router.page, items))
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
      <button class="tab" class:on={active} aria-label={t(i.label)} aria-current={active ? 'page' : undefined} title={t(i.label)} data-onboard-tip={navTip(i.page)} onclick={() => go(i.page)}>
        <span class="ic"><NavIcon name={i.icon} {active} size={18} /></span>
        <span class="word">{t(i.label)}</span>
      </button>
    {/each}
  </nav>
  <div class="mid" data-tauri-drag-region>
    <MusicQuery compact />
  </div>
  <NavCorner />
  <div class="win"><WindowControls history /></div>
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
</style>
