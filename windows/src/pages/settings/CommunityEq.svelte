<script lang="ts">
  import { account } from '../../lib/account.svelte'
  import { communityEqTicket } from '../../lib/community-eq.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { settingsPanel } from '../settings-section.svelte'
  import CommunityEqCatalog from './CommunityEqCatalog.svelte'

  const ticket = $derived(communityEqTicket())
</script>

<section class="community-eq" aria-labelledby="community-eq-heading">
  <h4 id="community-eq-heading">{t('Эквалайзер')}</h4>
  {#if settingsPanel.returnToEq}
    <button type="button" class="back" onclick={() => settingsPanel.close()}>{t('Назад к эквалайзеру')}</button>
  {/if}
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
  h4 { margin: 0; }
  p { margin: 0; color: var(--text-2); }
  .back { justify-self: start; text-decoration: underline; text-underline-offset: .2em; color: var(--text-2); min-height: 32px; }
  .back:hover { color: var(--text); }
</style>
