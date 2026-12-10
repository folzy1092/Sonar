<script lang="ts">
  // Шестерёнка и аватар для стилей без боковой панели (COMMUNITY Э2): «Чёлка» ставит их в островок кнопок окна,
  // «Вкладки в заголовке» — в правый конец полосы. То же, что внизу колонки Rail: настройки и профиль.
  import NavIcon from '../components/NavIcon.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { settings } from '../lib/settings.svelte'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
</script>

<div class="corner">
  <button
    class="btn press"
    class:on={settingsPanel.open}
    aria-label={t('Настройки')}
    title={t('Настройки')}
    aria-expanded={settingsPanel.open}
    data-onboard-tip="settings"
    onclick={() => settingsPanel.toggle()}
  >
    <NavIcon name="settings" active={settingsPanel.open} size={20} />
  </button>
  <button class="btn face press" aria-label={t('Профиль')} title={t('Профиль')} data-onboard-tip="sync" onclick={() => settingsPanel.show('account', 'profile')}>
    {#if settings.get('profile.avatar')}
      <img src={offline.src(settings.get('profile.avatar'), 64)} alt="" />
    {:else}
      <NavIcon name="user" size={18} />
    {/if}
  </button>
</div>

<style>
  .corner {
    display: flex;
    align-items: center;
    gap: var(--sp-1);
  }
  .btn {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 999px;
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .btn:hover,
  .btn.on {
    background: var(--hover);
    color: var(--text);
  }
  .face {
    overflow: hidden;
    background: var(--plate);
  }
  .face img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
</style>
