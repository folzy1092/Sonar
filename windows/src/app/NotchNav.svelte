<script lang="ts">
  // «Чёлка» (tabs.style = notch, COMMUNITY Э2): разделы в выемке, врезанной в верх карточки по центру. Активный —
  // значок с подписью на плашке, остальные — значки с подсказкой; плашка переезжает анимацией (use:indicator).
  // Сама выемка — маска карточки (lib/notch `cardCut`), этот блок лежит над ней и задаёт её размер.
  import NavIcon from '../components/NavIcon.svelte'
  import { router } from './router.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { indicator } from '../lib/indicator'
  import { t } from '../lib/i18n.svelte'
  import { activeTop, topItems } from './top-nav'
  import { navTip } from '../lib/tip-anchor'

  let { el = $bindable() }: { el?: HTMLElement } = $props()

  const items = topItems('notch')
  const on = $derived(activeTop(router.page, items))

  function go(page: (typeof items)[number]['page']) {
    settingsPanel.close()
    router.go(page)
  }
</script>

<nav class="notch-nav" bind:this={el} aria-label={t('Разделы')}>
  <div class="row" use:indicator={{ key: on, kind: 'pill' }}>
    {#each items as i (i.page)}
      {@const active = on === i.page}
      <button
        class="tab press"
        class:on={active}
        aria-label={t(i.label)}
        title={active ? null : t(i.label)}
        aria-current={active ? 'page' : undefined}
        data-onboard-tip={navTip(i.page)}
        onclick={() => go(i.page)}
      >
        <NavIcon name={i.icon} {active} size={20} />
        <span class="label" aria-hidden={!active}>{t(i.label)}</span>
      </button>
    {/each}
  </div>
</nav>

<style>
  .notch-nav {
    padding: 0 var(--sp-2) var(--sp-2);
  }
  .row {
    position: relative;
    display: flex;
    align-items: center;
    gap: var(--sp-1);
  }
  .row :global(.tab-ind.pill) {
    background: color-mix(in srgb, var(--accent) 16%, var(--plate));
  }
  .tab {
    display: flex;
    align-items: center;
    height: var(--ctl-m);
    padding: 0 var(--sp-2);
    border-radius: 999px;
    color: var(--text-2);
    transition: color var(--fast) var(--ease);
  }
  .tab:hover {
    color: var(--text);
  }
  .tab.on {
    color: var(--text);
  }
  /* подпись только у активного: ширина раскрывается плавно, плашка едет следом (ResizeObserver индикатора) */
  .label {
    display: inline-block;
    max-width: 0;
    overflow: hidden;
    white-space: nowrap;
    opacity: 0;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-weight: 600;
    transition:
      max-width var(--normal) var(--ease),
      opacity var(--normal) var(--ease),
      margin var(--normal) var(--ease);
  }
  .tab.on .label {
    max-width: calc(var(--card-w) * 0.7);
    margin-left: var(--sp-2);
    opacity: 1;
  }
  /* узкое окно (наименьшее у Sonar — 960) — без подписей, только значки */
  @media (max-width: 1023px) {
    .tab.on .label {
      max-width: 0;
      margin-left: 0;
      opacity: 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .label {
      transition: opacity 0.2s linear;
    }
  }
</style>
