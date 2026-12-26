<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import { account } from '../../lib/account.svelte'
  import { api } from '../../lib/api'
  import { lang, t } from '../../lib/i18n.svelte'
  import { importScopeEpoch, onImportScopeChange } from '../../lib/import-scope'
  import { offline } from '../../lib/offline.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { toast } from '../../lib/toast.svelte'
  import { SyncStatus, type Category } from './sync-status.svelte'

  const sync = new SyncStatus(
    api,
    () => account.signedIn && !offline.on,
    () => settings.verifiedProfileStamp(),
    result => toast.show({
      failed: t('Не удалось синхронизировать. Попробуй ещё раз.'),
      pending: t('Часть изменений ещё ждёт синхронизации'),
      more: t('Остались изменения на сервере'),
      unconfirmed: t('Не все изменения удалось подтвердить'),
      complete: t('Синхронизация завершена'),
    }[result]),
  )

  let epoch = $state(importScopeEpoch())
  onMount(() => {
    const off = onImportScopeChange(() => {
      sync.reset()
      epoch = importScopeEpoch()
    })
    return () => { off(); sync.reset() }
  })
  $effect(() => {
    if (!account.signedIn || epoch !== importScopeEpoch()) return
    const refresh = () => {
      if (!document.hidden && account.signedIn) void sync.refresh()
    }
    untrack(refresh)
    const timer = setInterval(refresh, 60_000)
    window.addEventListener('focus', refresh)
    return () => {
      clearInterval(timer)
      window.removeEventListener('focus', refresh)
      sync.reset()
    }
  })

  const rows = $derived({
    library: [t('Медиатека'), t('Повторить синхронизацию медиатеки')],
    plays: [t('Прослушивания'), t('Повторить синхронизацию прослушиваний')],
    images: [t('Изображения'), t('Повторить загрузку изображений')],
  })
  const blocked = $derived(!account.signedIn || offline.on || sync.busy !== null || sync.view.state !== 'ready')
  const date = (ms: number) => new Intl.DateTimeFormat(lang(), { dateStyle: 'medium', timeStyle: 'short' }).format(ms)
</script>

{#snippet action(label: string, only?: Category)}
  {@const busy = sync.busy === (only ?? 'all')}
  <button type="button" class="sync" class:busy aria-busy={busy} disabled={blocked}
    aria-label={label} title={label} onclick={sync.action(sync.view, only)}>
    <Icon name="refresh" size={16} />
  </button>
{/snippet}

<div class="set-row">
  <span class="set-text">
    <b>{t('Синхронизировать')}</b>
    <small>{account.signedIn ? t('Лайки и плейлисты между устройствами: сами раз в 2 минуты, по кнопке сразу') : t('Войди в аккаунт Sonar, лайки и плейлисты будут на всех устройствах')}</small>
    {#if account.signedIn}
      {#if sync.view.state === 'other_owner'}
        <small>{t('Для синхронизации войди в аккаунт, которому принадлежит эта медиатека.')}</small>
      {:else if sync.view.state === 'unavailable'}
        <small>{t('Не удалось проверить состояние синхронизации')}</small>
      {:else if sync.view.state === 'checking'}
        <small>{t('Проверяю…')}</small>
      {:else if sync.view.state === 'ready'}
        <small>{sync.view.lastSuccessMs
          ? t('Последняя синхронизация {time}', { time: date(sync.view.lastSuccessMs) })
          : t('Дата последней синхронизации неизвестна')}</small>
      {/if}
      {#if offline.on}<small>{t('Выйди из офлайн-режима для синхронизации')}</small>{/if}
    {/if}
  </span>
  {#if account.signedIn && sync.view.state === 'unavailable'}
    <button type="button" class="sync" aria-label={t('Проверить состояние синхронизации')}
      title={t('Проверить состояние синхронизации')} onclick={() => sync.refresh()}>
      <Icon name="refresh" size={16} />
    </button>
  {:else}
    {@render action(t('Синхронизировать'))}
  {/if}
</div>
{#if account.signedIn && sync.view.state === 'ready' && sync.view.pending.length}
  <div class="pending" role="group" aria-label={t('Ожидают синхронизации')}>
    <span>{t('Ожидают синхронизации')}</span>
    {#each sync.view.pending as item (item.category)}
      <div class="category">
        <span>{rows[item.category][0]}</span>
        <b>{item.count.toLocaleString(lang())}</b>
        {@render action(rows[item.category][1], item.category)}
      </div>
    {/each}
  </div>
{/if}

<style>
  .pending {
    display: grid;
    gap: 4px;
    padding: 0 0 9px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    overflow-wrap: anywhere;
  }
  .category {
    display: grid;
    grid-template-columns: 1fr auto auto;
    align-items: center;
    gap: 12px;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
  }
  .category b {
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
  .sync {
    display: grid;
    place-items: center;
    flex: none;
    width: 34px;
    height: 34px;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text);
  }
  .category .sync {
    background: transparent;
    color: var(--text-2);
  }
  .sync:not(:disabled):hover {
    background: var(--hover);
  }
  .sync:disabled {
    cursor: default;
    opacity: 0.5;
  }
  @media (prefers-reduced-motion: no-preference) {
    :global(html:not(.no-motion)) .sync.busy :global(svg) {
      animation: sync-spin 0.9s linear infinite;
    }
  }
  @keyframes sync-spin {
    to { rotate: 360deg; }
  }
</style>
