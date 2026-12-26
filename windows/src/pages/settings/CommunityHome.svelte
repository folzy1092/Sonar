<script lang="ts">
  import Icon from '../../components/Icon.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { settingsPanel } from '../settings-section.svelte'
</script>

<div class="categories">
  <button type="button" class="category press" onclick={() => settingsPanel.show('community', 'community-eq')}>
    <span class="mark"><Icon name="equalizer" size={24} /></span>
    <span class="text">
      <b>{t('Эквалайзер')}</b>
      <small>{t('Пресеты эквалайзера от слушателей Sonar')}</small>
    </span>
    <Icon name="chevronRight" size={18} />
  </button>
</div>

<style>
  .categories { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 300px), 1fr)); gap: var(--sp-3); max-width: 720px; }
  .category { display: flex; align-items: center; min-width: 0; text-align: left; gap: var(--sp-3); padding: var(--sp-4); background: var(--plate); border: 1px solid var(--card-line); border-radius: var(--radius-xl); transition: background var(--fast) var(--ease); }
  .category:hover { background: var(--hover); }
  .category:focus-visible { outline: 2px solid var(--accent); outline-offset: 3px; }
  .mark { width: var(--ctl-l); height: var(--ctl-l); border-radius: var(--radius-l); background: var(--surface-1); display: grid; place-items: center; color: var(--text); flex: none; }
  .text { min-width: 0; flex: 1; display: grid; gap: var(--sp-1); }
  .text b { font-size: calc(var(--fs-1) * var(--fs, 1)); }
  .text small { font-size: calc(var(--fs-2) * var(--fs, 1)); color: var(--text-2); }
  @media (prefers-reduced-motion: reduce) { .category { transition: none; } }
</style>
