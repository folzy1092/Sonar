<script lang="ts">
  // «Подписка → Sonar Deep», верх: своя Deep с сервера (`GET /me/subscription`), места в ней (раздаёт владелец
  // Echo · Pod · Fleet — юр-текст «Тарифы и места»), уйти с чужого места и внутренний баланс с рефералки (тратится
  // только на Deep). Без входа или без сервера — ничего не показывает: тарифы ниже работают и так.
  import { onMount } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import { account } from '../../lib/account.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import { serverApi, nick } from '../../lib/server-api'
  import { PLANS, SUB_NAME, rub, type PeriodId, type PlanId } from '../../lib/subscription'
  import { errorText } from '../../lib/api'
  import { toast } from '../../lib/toast.svelte'
  import { dateLong } from '../../lib/format'

  interface Member {
    username: string
    display_name: string
    avatar_url: string | null
    active?: boolean
  }
  interface SubState {
    deep: boolean
    plan: PlanId | null
    ends_at: number | null
    via: 'own' | 'seat' | null
    owner: Member | null
    seats: { total: number; members: Member[] } | null
    balance: number
    payments_enabled: boolean
  }

  let { plan, period, total }: { plan: PlanId; period: PeriodId; total: number } = $props()

  let info = $state<SubState | null>(null)
  let busy = $state(false)
  let who = $state('')

  const planName = (id: PlanId | null) => PLANS.find((p) => p.id === id)?.name ?? ''
  const until = $derived(info?.ends_at ? dateLong(new Date(info.ends_at).toISOString()) : '')
  const freeSeats = $derived(info?.seats ? info.seats.total - info.seats.members.length : 0)

  async function load() {
    if (!account.signedIn) return
    try {
      info = await serverApi<SubState>('GET', 'me/subscription')
    } catch {
      info = null   // сервер молчит — карточку не показываем, тарифы ниже работают
    }
  }

  /** Действие с местом или балансом: сервер отвечает новым состоянием; `/me` обновляем — замки Deep пересчитаются. */
  async function act(run: () => Promise<SubState>, done: string): Promise<boolean> {
    if (busy) return false
    busy = true
    try {
      info = await run()
      void account.refresh()
      toast.show(done)
      return true
    } catch (e) {
      toast.show(errorText(e))
      return false
    } finally {
      busy = false
    }
  }

  const give = () => {
    const name = who.trim().replace(/^@/, '')
    if (!name) return
    // ник стираем только когда место выдано: опечатку проще поправить, чем набирать заново
    void act(() => serverApi<SubState>('POST', 'me/subscription/seats', { username: name }), t('Место отдано @{u}', { u: name }))
      .then((ok) => ok && (who = ''))
  }
  const take = (m: Member) => act(() => serverApi<SubState>('DELETE', `me/subscription/seats/${nick(m.username)}`), t('Место освобождено'))
  const leave = () =>
    act(() => serverApi<SubState>('DELETE', `me/subscription/seats/${nick(account.user?.username ?? '')}`), t('Ты ушёл с места'))
  const payBalance = () =>
    act(() => serverApi<SubState>('POST', 'me/subscription/balance', { plan, period }), t('Оплачено с баланса'))

  onMount(() => {
    void load()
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
        <span class="mark" aria-hidden="true"><Icon name="waveform" size={20} /></span>
        <div class="text">
          {#if info.via === 'seat' && info.owner}
            <b>{t('Место в подписке @{u}', { u: info.owner.username })}</b>
            <small>{SUB_NAME} {planName(info.plan)} · {t('до {date}', { date: until })}</small>
          {:else}
            <b>{SUB_NAME} {planName(info.plan)}</b>
            <small>{t('до {date}', { date: until })} · {t('продлишь раньше — дни прибавятся')}</small>
          {/if}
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
            {#if m.active === false}<small>{t('не действует — мест в тарифе меньше')}</small>{/if}
            <button class="icon press" disabled={busy} onclick={() => take(m)} aria-label={t('Забрать место у @{u}', { u: m.username })}>
              <Icon name="x" size={14} />
            </button>
          </div>
        {/each}
        {#if freeSeats > 0}
          <form class="give" onsubmit={(e) => { e.preventDefault(); give() }}>
            <input id="deep-seat" aria-label={t('Кому отдать место')} bind:value={who} placeholder="@username" autocomplete="off" spellcheck="false" maxlength="33" />
            <button class="press" type="submit" disabled={busy || !who.trim()}>{t('Отдать место')}</button>
          </form>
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
  .member span {
    flex: 1;
  }
  .member.off span {
    opacity: 0.6;
  }
  .give {
    display: flex;
    gap: var(--sp-2);
  }
  .give input {
    flex: 1;
    min-width: 0;
    height: var(--ctl-m, 40px);
    padding: 0 12px;
    border-radius: 10px;
    border: 1px solid var(--card-line);
    background: transparent;
    color: inherit;
  }
  .give button,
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
  .give button:hover:not(:disabled) {
    background: var(--hover);
  }
  button:disabled {
    opacity: 0.5;
  }
</style>
