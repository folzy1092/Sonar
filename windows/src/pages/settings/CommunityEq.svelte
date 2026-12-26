<script lang="ts">
  import Icon from '../../components/Icon.svelte'
  import { account } from '../../lib/account.svelte'
  import { communityEqTicket } from '../../lib/community-eq.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { settingsPanel } from '../settings-section.svelte'
  import CommunityEqCatalog from './CommunityEqCatalog.svelte'

  const ticket = $derived(communityEqTicket())
</script>

<section class="community-eq" aria-label={t('Эквалайзер')}>
  <button type="button" class="back" onclick={() => settingsPanel.returnToEq ? settingsPanel.close() : settingsPanel.show('community', 'community-home')}>
    <Icon name="chevronLeft" size={16} />
    {t(settingsPanel.returnToEq ? 'Назад к эквалайзеру' : 'Назад к сообществу')}
  </button>
  {#if !account.signedIn}
    <p>{t('Войди в аккаунт Sonar, чтобы открыть каталог пресетов.')}</p>
  {:else if offline.on}
    <p>{t('Каталог недоступен офлайн. Добавленные пресеты остались в эквалайзере.')}</p>
  {:else if ticket && settingsPanel.open}
    {#key ticket}<CommunityEqCatalog {ticket} />{/key}
  {/if}
</section>

<style>
  .community-eq { display: grid; gap: 10px; }
  p { margin: 0; color: var(--text-2); }
  .back { justify-self: start; display: inline-flex; align-items: center; gap: var(--sp-1); color: var(--text-2); min-height: var(--ctl-m); }
  .back:hover { color: var(--text); }
</style>
