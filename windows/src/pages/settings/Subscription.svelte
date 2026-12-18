<script lang="ts">
  // Подписка → Sonar Deep (решение владельца 2026-11-18): тариф по числу мест (Ping · Echo · Pod · Fleet),
  // срок, что входит, и «Перейти к оплате» — оплата на сайте (`lib/subscription.ts` `payUrl`, Platega через сервер).
  // Своя подписка, места и баланс — `DeepStatus.svelte` (сервер). Цены — черновик до утверждения владельцем.
  import Icon from '../../components/Icon.svelte'
  import { api } from '../../lib/api'
  import { cascade } from '../../lib/cascade'
  import { indicator } from '../../lib/indicator'
  import { t, tn } from '../../lib/i18n.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { cleanUsername } from '../../lib/avatar'
  import { PERIODS, PERKS, PLANS, SUB_NAME, payUrl, price, rub, savedPercent, type PeriodId, type PlanId } from '../../lib/subscription'
  import { myPaymentsOpen, myRealSubscription } from '../../lib/my-subscription.svelte'
  import AccessCard from './AccessCard.svelte'
  import DeepStatus from './DeepStatus.svelte'
  import DevBadge from '../../components/profile/DevBadge.svelte'
  import { toast } from '../../lib/toast.svelte'

  let planId = $state<PlanId>('ping')
  let periodId = $state<PeriodId>('1m')
  const plan = $derived(PLANS.find((p) => p.id === planId) ?? PLANS[0])
  const period = $derived(PERIODS.find((p) => p.id === periodId) ?? PERIODS[0])
  const total = $derived(price(plan, period))
  // статус аккаунта — настоящий (`subscriptionOf`, `GET /me` → `subscription`): режим тестирования Free карточку «Dev» не прячет
  const sub = $derived(myRealSubscription())
  // оплата на сервере выключена — покупку не предлагаем: кнопка неактивна, причина рядом
  const payOpen = $derived(myPaymentsOpen())

  const periodLabel = (months: number) =>
    months === 12 ? t('1 год') : tn(months, ['{n} месяц', '{n} месяца', '{n} месяцев']).replace('{n}', String(months))
  /** Строка под тарифами: на скольких Deep. 1–3 друга — словами, больше (если тарифы вырастут) — числом. */
  const seatsNote = (seats: number): string => {
    const friends = seats - 1
    if (friends <= 0) return t('Deep только для тебя')
    if (friends === 1) return t('Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar')
    if (friends === 2) return t('Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar')
    if (friends === 3) return t('Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar')
    return tn(friends, [
      'Deep для тебя и ещё {n} друга, у которого есть аккаунт Sonar',
      'Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar',
      'Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar',
    ]).replace('{n}', String(friends))
  }

  function pay() {
    if (!payOpen) return
    const url = payUrl(plan.id, period.id, cleanUsername(settings.get('profile.username')) || null)
    api.openUrl(url).catch(() => toast.show(url))
  }
</script>

<DeepStatus plan={plan.id} period={period.id} {total} />

<AccessCard />

{#if sub.tier === 'dev'}
  <section class="dev-card" aria-label={t('Твоя подписка')}>
    <span class="dev-mark" aria-hidden="true"><Icon name="waveform" size={20} /></span>
    <div class="dev-text">
      <span class="dev-title">
        <b>{SUB_NAME}</b>
        <DevBadge size={11} />
        <small>· {sub.until ?? t('без срока')}</small>
      </span>
      <small>{t('Ты разработчик Sonar: всё Sonar Deep открыто, лимитов нет. Тарифы ниже для остальных.')}</small>
    </div>
  </section>
{/if}

<div class="sub">
  <div class="left">
    <div class="seg" role="radiogroup" aria-label={t('Тариф')} use:indicator={{ key: planId, kind: 'pill' }}>
      {#each PLANS as p (p.id)}
        <button class="seg-b" class:on={planId === p.id} role="radio" aria-checked={planId === p.id} onclick={() => (planId = p.id)}>
          {p.name}
        </button>
      {/each}
    </div>
    <!-- все строки тарифов в одной клетке сетки: высота — по самой длинной, смена — только прозрачностью -->
    <div class="seats">
      {#each PLANS as p (p.id)}
        <small class="seat" class:on={planId === p.id} aria-hidden={planId !== p.id}>{seatsNote(p.seats)}</small>
      {/each}
    </div>

    <b class="label">{t('Срок')}</b>
    <div class="periods" role="radiogroup" aria-label={t('Срок')}>
      {#each PERIODS as pr (pr.id)}
        <button class="period press" class:on={periodId === pr.id} role="radio" aria-checked={periodId === pr.id} onclick={() => (periodId = pr.id)}>
          <span class="top">
            {periodLabel(pr.months)}
            {#if periodId === pr.id}<Icon name="check" size={16} />{/if}
          </span>
          <span class="cost">
            <b>{rub(price(plan, pr))}</b>
            {#if savedPercent(plan, pr)}<small>−{savedPercent(plan, pr)}&nbsp;%</small>{/if}
          </span>
        </button>
      {/each}
    </div>
  </div>

  <aside class="card">
    <small class="muted">{t('Подписка на {period}', { period: periodLabel(period.months) })}</small>
    {#key planId}
      <h3 class="name">{SUB_NAME} {plan.name}</h3>
    {/key}
    <ul class="perks" use:cascade={planId}>
      {#each PERKS as perk (perk)}
        <li><Icon name="check" size={15} />{t(perk)}</li>
      {/each}
    </ul>
    <p class="free">{t('Музыка, лайки, плейлисты, синхронизация и скачивание треков: бесплатно.')}</p>
    <b class="total">{rub(total)}</b>
    <button class="pay press" disabled={!payOpen} onclick={pay}>{t('Перейти к оплате')}<Icon name="link" size={15} /></button>
    <small class="muted">
      {payOpen
        ? t('Оплата откроется на сайте Sonar. Подписка придёт на аккаунт, с которого ты её оформил.')
        : t('Оплата сейчас выключена: покупать нечего, ограничений бесплатного нет.')}
    </small>
  </aside>
</div>

<style>
  .dev-card {
    display: flex;
    align-items: center;
    gap: 14px;
    margin-bottom: 20px;
    padding: 16px 18px;
    border-radius: 16px;
    border: 1px solid color-mix(in srgb, var(--accent) 40%, var(--card-line));
    background: var(--plate);
    box-shadow: var(--sheen);
    animation: dev-card-in var(--normal, 0.26s) var(--ease) both;
  }
  .dev-mark {
    flex: none;
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    border-radius: 12px;
    background: color-mix(in srgb, var(--accent) 22%, transparent);
    color: var(--accent);
  }
  .dev-text {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
  }
  .dev-title {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
  }
  .dev-title b {
    font-size: calc(16px * var(--fs, 1));
    font-weight: 800;
  }
  .dev-title small,
  .dev-text > small {
    color: var(--text-2);
  }
  @keyframes dev-card-in {
    from {
      opacity: 0;
      transform: translateY(6px);
    }
  }
  .sub {
    display: grid;
    grid-template-columns: minmax(0, 1.4fr) minmax(260px, 1fr);
    gap: 24px;
    align-items: start;
  }
  /* ширина панели настроек, не окна (окно не уже 960) */
  @container (max-width: 620px) {
    .sub {
      grid-template-columns: 1fr;
    }
  }
  .left {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .seg {
    position: relative;
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    padding: 4px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
  }
  .seg-b {
    position: relative;
    z-index: 1;
    height: 36px;
    border-radius: 999px;
    color: var(--text-2);
    font-weight: 600;
    transition: color var(--fast) var(--ease);
  }
  .seg-b:hover {
    color: var(--text);
  }
  .seg-b.on {
    color: var(--accent-ink);
  }
  .seg :global(.tab-ind.pill) {
    background: var(--accent);
  }
  .seats {
    display: grid;
    margin: -2px 4px 0;
  }
  .seat {
    grid-area: 1 / 1;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.4;
    opacity: 0;
    transition: opacity var(--normal, 0.26s) var(--ease);
  }
  .seat.on {
    opacity: 1;
  }
  .label {
    margin-top: 4px;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
  }
  .periods {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 8px;
  }
  .period {
    display: flex;
    flex-direction: column;
    gap: 14px;
    padding: 16px 18px;
    border-radius: 14px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    text-align: left;
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      border-color var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .period:hover {
    background: var(--hover);
    color: var(--text);
  }
  .period.on {
    color: var(--text);
    border-color: color-mix(in srgb, var(--accent) 55%, transparent);
    background: color-mix(in srgb, var(--accent) 10%, var(--plate));
  }
  .period:active {
    transform: scale(0.98);
  }
  .top {
    display: flex;
    justify-content: space-between;
    align-items: center;
    font-weight: 600;
  }
  .cost {
    display: flex;
    align-items: baseline;
    gap: 8px;
  }
  .cost b {
    color: var(--text);
    font-size: calc(20px * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  .cost small {
    color: var(--text-2);
  }
  .card {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 22px;
    border-radius: 18px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
  }
  .muted {
    color: var(--text-2);
  }
  .name {
    margin: 2px 0 0;
    font-size: calc(26px * var(--fs, 1));
    font-weight: 800;
    letter-spacing: -0.02em;
    animation: name-in var(--normal, 0.24s) var(--ease) both;
  }
  @keyframes name-in {
    from {
      opacity: 0;
      transform: translateY(4px);
    }
  }
  .perks {
    display: flex;
    flex-direction: column;
    gap: 9px;
    margin: 14px 0 6px;
    padding: 0;
    list-style: none;
  }
  .perks li {
    display: flex;
    gap: 10px;
    align-items: flex-start;
    font-weight: 500;
  }
  .perks :global(svg) {
    flex: none;
    margin-top: 2px;
    color: var(--accent);
  }
  .free {
    margin: 4px 0 8px;
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
  }
  .total {
    font-size: calc(30px * var(--fs, 1));
    font-weight: 800;
    font-variant-numeric: tabular-nums;
  }
  .pay {
    display: inline-flex;
    justify-content: center;
    align-items: center;
    gap: 8px;
    height: 44px;
    margin: 8px 0 4px;
    border-radius: 12px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 700;
    transition:
      filter var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .pay:disabled {
    opacity: 0.45;
    cursor: default;
    filter: none;
    transform: none;
  }
  .pay:hover:not(:disabled) {
    filter: brightness(1.08);
  }
  .pay:active {
    transform: scale(0.98);
  }
  @media (prefers-reduced-motion: reduce) {
    .name {
      animation: none;
    }
    .dev-card {
      animation-name: dev-card-fade;
    }
    .period:active,
    .pay:active {
      transform: none;
    }
  }
  @keyframes dev-card-fade {
    from {
      opacity: 0;
    }
  }
</style>
