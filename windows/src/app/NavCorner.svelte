<script lang="ts">
  // «Сообщество», шестерёнка и аватар для стилей без боковой панели (COMMUNITY Э2): «Чёлка» ставит их в островок
  // кнопок окна, «Вкладки в заголовке» — в правый конец полосы. То же, что внизу колонки Rail: страница сообщества,
  // настройки и панель аватара (друзья, сообщения; точка — есть непрочитанное, на кнопке «Сообщество» и на аватаре).
  import NavIcon from '../components/NavIcon.svelte'
  import { router } from './router.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { settings } from '../lib/settings.svelte'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import AvatarPanel from './AvatarPanel.svelte'
  import { avatarUnread } from './avatar-unread.svelte'

  let avatarOpen = $state(false)
  let avatarBtn = $state<HTMLElement | undefined>()
  const unread = $derived(avatarUnread.on)
  const avatarLabel = $derived(unread ? t('Друзья и сообщения, есть непрочитанные') : t('Друзья и сообщения'))
</script>

<div class="corner">
  <span class="who">
    <button
      class="btn press"
      class:on={router.page === 'community'}
      aria-label={t('Сообщество')}
      title={t('Сообщество')}
      aria-current={router.page === 'community' ? 'page' : undefined}
      onclick={() => {
        settingsPanel.close()
        router.go('community')
      }}
    >
      <NavIcon name="globe" active={router.page === 'community'} size={20} />
    </button>
    {#if unread}<span class="unread-dot" aria-hidden="true"></span>{/if}
  </span>
  <button
    class="btn press"
    class:on={settingsPanel.open}
    aria-label={t('Настройки')}
    title={t('Настройки')}
    aria-expanded={settingsPanel.open}
    data-onboard-tip="settings sync"
    onclick={() => settingsPanel.toggle()}
  >
    <NavIcon name="settings" active={settingsPanel.open} size={20} />
  </button>
  <span class="who">
    <button
      class="btn press"
      class:on={avatarOpen}
      bind:this={avatarBtn}
      aria-label={avatarLabel}
      title={avatarLabel}
      aria-expanded={avatarOpen}
      aria-haspopup="dialog"
      onclick={() => (avatarOpen = !avatarOpen)}
    >
      <span class="face">
        {#if settings.get('profile.avatar')}
          <img src={offline.src(settings.get('profile.avatar'), 64)} alt="" />
        {:else}
          <NavIcon name="user" size={18} />
        {/if}
      </span>
    </button>
    {#if unread}<span class="unread-dot" aria-hidden="true"></span>{/if}
  </span>
</div>

<AvatarPanel open={avatarOpen} anchor={avatarBtn} placement="below" onclose={() => (avatarOpen = false)} />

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
  .who {
    position: relative;
    display: grid;
  }
  .face {
    display: grid;
    place-items: center;
    width: 100%;
    height: 100%;
    border-radius: 999px;
    overflow: hidden;
    background: var(--plate);
  }
  .unread-dot {
    position: absolute;
    top: 2px;
    right: 2px;
    width: 9px;
    height: 9px;
    border-radius: 50%;
    background: var(--text);
    border: 2px solid var(--bg);
    pointer-events: none;
  }
  .face img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
</style>
