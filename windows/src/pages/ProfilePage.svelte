<script lang="ts">
  import CopyProfileLink from '../components/CopyProfileLink.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import ProfileView from './profile/ProfileView.svelte'
  import { t } from '../lib/i18n.svelte'
  import { profileUrl } from '../lib/public-profile'
  import { indicator } from '../lib/indicator'
  import { account } from '../lib/account.svelte'
  import { friends } from '../lib/friends.svelte'
  import { offline } from '../lib/offline.svelte'
  import { settingsPanel } from './settings-section.svelte'

  const modes = [['guest', 'Гость'], ['friend', 'Друг'], ['blocked', 'В блокировке']] as const
  type Mode = (typeof modes)[number][0]
  let viewer = $state<Mode>('guest')
  let retry = $state(0)
  const username = $derived(account.user?.username ?? '')
  const url = $derived(profileUrl(username))
  // Пересоздание блока убирает старые данные сразу, в том числе при A → B → A.
  const scope = $derived(JSON.stringify([account.server, account.user?.id, account.sessionGeneration, viewer, retry]))

  function navigate(event: KeyboardEvent, index: number) {
    const n = modes.length
    const next = { ArrowRight: (index + 1) % n, ArrowLeft: (index + n - 1) % n, Home: 0, End: n - 1 }[event.key]
    if (next === undefined) return
    event.preventDefault()
    viewer = modes[next][0]
    const group = (event.currentTarget as HTMLElement).parentElement
    group?.querySelectorAll<HTMLButtonElement>('button')[next]?.focus()
  }
</script>

<div class="preview">
  <div class="bar">
    <span class="badge"><Icon name="eye" size={18} /></span>
    <span class="text">
      <b>{viewer === 'blocked' ? t('Если ты заблокировал человека') : viewer === 'friend' ? t('Так твой профиль увидят друзья') : t('Так твой профиль увидят по ссылке')}</b>
      <small>{url ?? t('Задай @username в Аккаунт → Профиль — тогда появится ссылка')}</small>
    </span>
    <span class="actions">
      <CopyProfileLink {username} />
      <button class="edit press" onclick={() => settingsPanel.show('account', 'profile')}>
        <Icon name="pencil" size={16} />{t('Изменить профиль')}
      </button>
    </span>
  </div>

  <div class="chips" role="radiogroup" aria-label={t('Чьими глазами')} use:indicator={{ key: viewer, kind: 'pill' }}>
    {#each modes as [id, label], i (id)}
      <button class="chip" class:on={viewer === id} role="radio" aria-checked={viewer === id} tabindex={viewer === id ? 0 : -1}
        onkeydown={(e) => navigate(e, i)} onclick={() => (viewer = id)}>{t(label)}</button>
    {/each}
  </div>

  {#if !account.signedIn || !account.user?.id}
    <EmptyState icon="eye" title={t('Войди в аккаунт Sonar, чтобы открыть профиль')} />
  {:else if offline.on}
    <EmptyState icon="eye" title={t('Офлайн-режим')} text={t('Для предпросмотра нужен интернет')} />
  {:else}
    {#key scope}
      {#await friends.preview(viewer)}
        <div class="status" role="status">{t('Загрузка…')}</div>
      {:then profile}
        {#if profile && viewer !== 'blocked'}
          <ProfileView {profile} loading={false} look={profile.look} own preview={viewer} />
        {:else}
          <EmptyState icon="lock" title={t('Профиль не виден из заблокированного аккаунта')} text={t('По открытой ссылке без входа видны те же разделы, что и гостю.')} />
        {/if}
      {:catch}
        <div class="status" role="status">
          {t('Не удалось получить профиль с сервера')}
          <button class="edit press" onclick={() => retry++}>{t('Повторить')}</button>
        </div>
      {/await}
    {/key}
  {/if}
</div>

<style>
  .preview :global(.empty > *) {
    max-inline-size: 100%;
  }
  .status {
    display: grid;
    justify-items: center;
    gap: 8px;
    padding-block: 32px;
    color: var(--text-2);
  }
  .chips {
    flex-wrap: wrap;
    display: flex;
    gap: 8px;
    margin-bottom: -12px;
  }
  .chip {
    min-height: 34px;
    overflow-wrap: anywhere;
    padding: 0 16px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text-2);
    font-weight: 600;
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .chip:hover {
    color: var(--text);
    background: var(--hover);
  }
  .chip.on {
    background: transparent;
    border-color: transparent;
    color: var(--accent-ink);
  }
  .chips :global(.tab-ind.pill) {
    background: var(--accent);
  }
  .preview {
    overflow-wrap: anywhere;
    display: flex;
    flex-direction: column;
    gap: 28px;
    /* строки поиска на этой странице нет — плашка ниже «чёлки» с кнопками окна */
    padding-top: 34px;
  }
  .bar {
    flex-wrap: wrap;
    display: flex;
    align-items: center;
    gap: 14px;
    padding: 12px 14px;
    border-radius: var(--radius-l);
    border: 1px dashed var(--border-strong);
    background: var(--plate);
  }
  .badge {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 18%, transparent);
    color: var(--accent);
  }
  .text {
    display: flex;
    flex-direction: column;
    gap: 1px;
    min-width: 0;
    flex: 1 1 200px;
    overflow-wrap: anywhere;
  }
  .text b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 600;
  }
  .text small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .actions :global(.copy) {
    max-width: 100%;
    white-space: normal;
    min-height: 36px;
    height: auto;
    padding-block: 6px;
  }
  .actions {
    min-width: 0;
    overflow-wrap: anywhere;
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 8px;
  }
  .edit {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    min-height: 36px;
    padding: 6px 16px;
    border-radius: 10px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .edit:hover {
    background: var(--hover);
    color: var(--text);
  }
</style>
