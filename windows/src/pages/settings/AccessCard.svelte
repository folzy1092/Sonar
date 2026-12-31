<script lang="ts">
  // «Подписка → Sonar Deep»: почему функции открыты (основание доступа), отдельно — оплата и состояние платежей на
  // сервере (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»). Подтверждённому сервером Dev — переключатель «Тестировать как
  // бесплатный пользователь»: режим живёт только в памяти этого окна (`lib/free-test.svelte.ts`), права — `lib/access.ts`.
  import Icon from '../../components/Icon.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import { BASIS_TEXT } from '../../lib/access'
  import { t } from '../../lib/i18n.svelte'
  import {
    myAccessBasis,
    myPaidSubscription,
    myPaymentsOpen,
    setTestFree,
    testFreeAvailable,
    testFreeOn,
  } from '../../lib/my-subscription.svelte'
  import { FREE_LIMITS, FREE_REMOTE_DEVICES, PLANS } from '../../lib/subscription'

  const basis = $derived(myAccessBasis())
  const paid = $derived(myPaidSubscription())
  const testing = $derived(testFreeOn())
  const planName = (id: string | null) => PLANS.find((p) => p.id === id)?.name ?? 'Deep'

  /** Оплата — только настоящая подписка или место, без «Dev» и режима тестирования. */
  const payment = $derived(
    paid.tier !== 'deep'
      ? t('Нет оплаченной подписки')
      : paid.seat
        ? t('Место в подписке {plan}', { plan: planName(paid.plan) })
        : paid.until
          ? `${t('Sonar Deep {plan}', { plan: planName(paid.plan) })} · ${t('Общий срок подписки до {date}', { date: paid.until })}`
          : t('Sonar Deep {plan}', { plan: planName(paid.plan) }),
  )
</script>

<section class="access" class:testing aria-label={t('Доступ к функциям')}>
  <div class="rows">
    <div class="row">
      <small>{t('Доступ к функциям')}</small>
      <b>{t(BASIS_TEXT[basis])}</b>
    </div>
    <div class="row">
      <small>{t('Оплата')}</small>
      <b>{payment}</b>
    </div>
    {#if basis !== 'guest'}
      <div class="row">
        <small>{t('Платежи на сервере')}</small>
        <b>{myPaymentsOpen() ? t('Включены') : t('Выключены')}</b>
      </div>
    {/if}
  </div>

  {#if testFreeAvailable()}
    <div class="test">
      <Switch
        title={t('Тестировать как бесплатный пользователь')}
        hint={t('Только на этом устройстве и до перезапуска. Данные и настройки звука не меняются')}
        on={testing}
        onchange={(v) => setTestFree(v)}
      />
      {#if testing}
        <p class="note">
          <Icon name="info" size={15} />
          <span>
            {t('Сейчас действуют пределы бесплатного: до {playlists} своих плейлистов, перенос до {tracks} треков, кэш до {cache} ГБ, до {remote} телефонов-пультов; сведение, реверб и пространство 3D+ не звучат.', {
              playlists: FREE_LIMITS.playlists,
              tracks: FREE_LIMITS.import_tracks,
              cache: FREE_LIMITS.cache_mb / 1024,
              remote: FREE_REMOTE_DEVICES,
            })}
            {t('Сервер проверяет свои права сам: сборки, чаты, комнаты и админка остаются как у Dev.')}
          </span>
        </p>
        <button class="exit press" onclick={() => setTestFree(false)}>{t('Выйти из режима тестирования')}</button>
      {/if}
    </div>
  {/if}
</section>

<style>
  .access {
    display: flex;
    flex-direction: column;
    gap: 12px;
    margin-bottom: 20px;
    padding: 16px 18px;
    border-radius: 16px;
    border: 1px solid var(--card-line);
    background: var(--plate);
    transition: border-color var(--fast) var(--ease);
  }
  .access.testing {
    border-color: color-mix(in srgb, var(--accent) 55%, var(--card-line));
  }
  .rows {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
    gap: 12px;
  }
  .row {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }
  .row small {
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
  }
  .row b {
    font-weight: 700;
  }
  .test {
    display: flex;
    flex-direction: column;
    gap: 10px;
    padding-top: 10px;
    border-top: 1px solid var(--card-line);
  }
  .note {
    display: flex;
    gap: 8px;
    margin: 0;
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.45;
  }
  .note :global(svg) {
    flex: none;
    margin-top: 2px;
    color: var(--accent);
  }
  .exit {
    align-self: flex-start;
    height: 36px;
    padding: 0 16px;
    border-radius: 10px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 700;
  }
  .exit:active {
    transform: scale(0.98);
  }
  @media (prefers-reduced-motion: reduce) {
    .exit:active {
      transform: none;
    }
  }
</style>
