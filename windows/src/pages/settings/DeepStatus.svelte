<script lang="ts">
  // «Подписка → Sonar Deep», верх: своя Deep с сервера (`GET /me/subscription`), места в ней (раздаёт владелец
  // Echo · Pod · Fleet — юр-текст «Тарифы и места»), уйти с чужого места и внутренний баланс с рефералки (тратится
  // только на Deep). Без входа или без сервера — ничего не показывает: тарифы ниже работают и так.
  import { onMount, untrack } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import { account } from '../../lib/account.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import { serverApi, nick } from '../../lib/server-api'
  import { PLANS, SUB_NAME, rub, type PeriodId, type PlanId } from '../../lib/subscription'
  import { errorText } from '../../lib/api'
  import { toast } from '../../lib/toast.svelte'
  import { dateLong, localDay } from '../../lib/format'
  import { friends } from '../../lib/friends.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { candidatesOf, seatsEmpty, subscriptionTimeline, type SubscriptionSchedule } from './deep-seats'

  interface Member {
    username: string
    display_name: string
    avatar_url: string | null
    active?: boolean
  }
  interface SubState extends SubscriptionSchedule {
    deep: boolean
    plan: PlanId | null
    ends_at: number | null
    via: 'own' | 'seat' | null
    owner: Member | null
    seats: { total: number; members: Member[]; candidates?: Member[] } | null
    balance: number
    payments_enabled: boolean
  }

  let { plan, period, total }: { plan: PlanId; period: PeriodId; total: number } = $props()

  // Окно настроек может оставаться открытым при смене профиля, включая A → B → A.
  const owner = $derived(account.signedIn && account.user?.id
    ? JSON.stringify([account.server, account.user.id, account.sessionGeneration])
    : null)
  let reply = $state<{ owner: string; data: SubState } | null>(null)
  const info = $derived(reply?.owner === owner ? reply.data : null)
  let sequence = 0
  let busy = $state(false)

  const planName = (id: PlanId | null) => PLANS.find((p) => p.id === id)?.name ?? ''
  const timeline = $derived(subscriptionTimeline(info))
  const until = (date: number) => dateLong(localDay(date))
  const freeSeats = $derived(info?.seats ? info.seats.total - info.seats.members.length : 0)
  const candidates = $derived(candidatesOf(info?.seats))
  const empty = $derived(seatsEmpty(friends.list ? friends.list.length : null))

  async function load() {
    const scope = owner
    if (!scope || busy) return
    const request = ++sequence
    const data = await serverApi<SubState>('GET', 'me/subscription').catch(() => null)
    if (owner === scope && request === sequence) reply = data ? { owner: scope, data } : null
  }

  /** Действие с местом или балансом: сервер отвечает новым состоянием; `/me` обновляем — замки Deep пересчитаются. */
  async function act(run: () => Promise<SubState>, done: string): Promise<boolean> {
    const scope = owner
    if (!scope || !info || busy) return false
    const request = ++sequence
    const current = () => owner === scope && request === sequence
    busy = true
    try {
      const data = await run()
      if (!current()) return false
      reply = { owner: scope, data }
      void account.refresh()
      toast.show(done)
      return true
    } catch (e) {
      if (current()) toast.show(errorText(e))
      return false
    } finally {
      if (current()) busy = false
    }
  }

  // не друг (`not_friends`) сервер не пропустит: act покажет его текст «Место можно отдать только другу»
  const give = (m: Member) =>
    act(() => serverApi<SubState>('POST', 'me/subscription/seats', { username: m.username }), t('Место отдано @{u}', { u: m.username }))
  const take = (m: Member) => act(() => serverApi<SubState>('DELETE', `me/subscription/seats/${nick(m.username)}`), t('Место освобождено'))
  const leave = () =>
    act(() => serverApi<SubState>('DELETE', `me/subscription/seats/${nick(account.user?.username ?? '')}`), t('Ты ушёл с места'))
  const payBalance = () =>
    act(() => serverApi<SubState>('POST', 'me/subscription/balance', { plan, period }), t('Оплачено с баланса'))

  $effect(() => {
    reply = null
    busy = false
    if (owner) untrack(() => {
      void load()
      // «нет друзей» и «у всех уже есть Deep» различаем по списку друзей
      if (!friends.list) void friends.refresh()
    })
  })

  onMount(() => {
    // вернулся с сайта после оплаты — подтянуть подписку
    const onFocus = () => {
      void load()
      void account.refresh()
    }
    window.addEventListener('focus', onFocus)
    return () => window.removeEventListener('focus', onFocus)
  })
</script>

{#if info && (info.deep || info.balance > 0)}
  <section class="deep" aria-label={t('Твоя подписка')} use:cascade={info.deep}>
    {#if info.deep}
      <div class="row">
        <span class="mark" aria-hidden="true"><Icon name="deep" size={20} /></span>
        <div class="text">
          {#if info.via === 'seat' && info.owner}
            <b>{t('Место в подписке @{u}', { u: info.owner.username })}</b>
            <small>{SUB_NAME} {planName(info.plan)}</small>
          {:else}
            <b>{SUB_NAME} {planName(info.plan)}</b>
          {/if}
          {#if timeline.planEnd !== null}<small>{t('Текущий тариф до {date}', { date: until(timeline.planEnd) })}</small>{/if}
          {#if timeline.nextPlan && timeline.nextStart !== null}
            <small>{t('Затем {plan} с {date}', { plan: planName(timeline.nextPlan), date: until(timeline.nextStart) })}</small>
          {/if}
          {#if timeline.totalEnd !== null && timeline.totalEnd !== timeline.planEnd}
            <small>{t('Общий срок подписки до {date}', { date: until(timeline.totalEnd) })}</small>
          {/if}
          {#if info.via !== 'seat'}<small>{t('продлишь раньше, дни прибавятся')}</small>{/if}
        </div>
        {#if info.via === 'seat'}
          <button class="ghost press" disabled={busy} onclick={leave}>{t('Уйти с места')}</button>
        {/if}
      </div>
    {/if}

    {#if info.seats && info.seats.total > 0}
      <div class="seats">
        <b class="label">{t('Места: занято {n} из {total}', { n: info.seats.members.length, total: info.seats.total })}</b>
        {#each info.seats.members as m (m.username)}
          <div class="member" class:off={m.active === false}>
            <span>@{m.username}</span>
            {#if m.active === false}<small>{t('не действует: мест в тарифе меньше')}</small>{/if}
            <button class="icon press" disabled={busy} onclick={() => take(m)} aria-label={t('Забрать место у @{u}', { u: m.username })}>
              <Icon name="x" size={14} />
            </button>
          </div>
        {/each}
        {#if freeSeats > 0}
          <b class="label">{t('Пригласить в подписку')}</b>
          {#each candidates as c (c.username)}
            <div class="member">
              <span class="ava" aria-hidden="true">
                {#if c.avatar_url}<img src={offline.src(c.avatar_url)} alt="" loading="lazy" draggable="false" />{:else}{[...(c.display_name || c.username)][0].toUpperCase()}{/if}
              </span>
              <span class="who">
                @{c.username}
                {#if c.display_name && c.display_name !== c.username}<small>{c.display_name}</small>{/if}
              </span>
              <button class="give press" disabled={busy} onclick={() => give(c)}>{t('Отдать место')}</button>
            </div>
          {:else}
            <small class="none">
              {#if empty === 'no_friends'}{t('Места можно отдать только друзьям. Добавь друзей в «Сообществе»')}
              {:else if empty === 'all_deep'}{t('У всех друзей уже есть Sonar Deep')}
              {:else}{t('Здесь появятся друзья без Sonar Deep')}{/if}
            </small>
          {/each}
        {/if}
      </div>
    {/if}

    {#if info.balance > 0}
      <div class="row balance">
        <div class="text">
          <b>{t('Баланс: {sum}', { sum: rub(info.balance) })}</b>
          <small>{t('Копится с приглашений, тратится только на Sonar Deep, вывести нельзя.')}</small>
        </div>
        <button class="ghost press" disabled={busy || info.balance < total} onclick={payBalance}
          title={info.balance < total ? t('На балансе не хватает на выбранный тариф') : ''}>
          {t('Оплатить с баланса')}
        </button>
      </div>
    {/if}
  </section>
{/if}

<style>
  .deep {
    display: grid;
    gap: 14px;
    margin-bottom: 20px;
    padding: 16px 18px;
    border-radius: 16px;
    border: 1px solid color-mix(in srgb, var(--accent) 40%, var(--card-line));
    background: var(--plate);
  }
  .row {
    display: flex;
    align-items: center;
    gap: 14px;
  }
  .mark {
    flex: none;
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    border-radius: 12px;
    background: color-mix(in srgb, var(--accent) 22%, transparent);
    color: var(--accent);
  }
  .text {
    display: flex;
    flex-direction: column;
    gap: var(--sp-1);
    flex: 1;
    min-width: 0;
  }
  .text small,
  .member small {
    color: var(--muted);
  }
  .seats {
    display: grid;
    gap: var(--sp-2);
  }
  .label {
    font-size: 13px;
  }
  .member {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 8px 10px;
    border-radius: 10px;
    background: var(--hover);
  }
  .member > span:not(.ava) {
    flex: 1;
    min-width: 0;
  }
  .member.off > span {
    opacity: 0.6;
  }
  .who small {
    margin-left: 6px;
  }
  .ava {
    flex: none;
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: 50%;
    overflow: hidden;
    background: color-mix(in srgb, var(--accent) 22%, transparent);
    font-size: 12px;
  }
  .ava img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .none {
    color: var(--muted);
  }
  .give,
  .ghost {
    height: var(--ctl-m, 40px);
    padding: 0 14px;
    border-radius: 10px;
    border: 1px solid var(--card-line);
    background: var(--plate);
    color: inherit;
    white-space: nowrap;
  }
  .icon {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: 8px;
    border: 0;
    background: transparent;
    color: inherit;
  }
  .icon:hover,
  .ghost:hover:not(:disabled),
  .give:hover:not(:disabled) {
    background: var(--hover);
  }
  button:disabled {
    opacity: 0.5;
  }
</style>
