// Живая часть вкладки «Подписка» кабинета (docs/WEB_ACCOUNT.md Э3). Подписку и ник берёт из `GET /api/web/me`,
// включена ли оплата и какие способы открыты — из `GET /api/config` (как /pay), заказ создаёт `POST /api/pay/orders`.
// Логика (какие тарифы закрыты, подписи) — `lib/account-subscription.ts`, покрыта тестами.
import { apiErrorKind, errorCode } from '../lib/account'
import {
  NO_DEEP,
  allowedPlan,
  contextLine,
  hasLockedPlans,
  isPlanLocked,
  orderErrorKey,
  payLabel,
  readAccountSession,
  startingPlan,
  summaryLine,
  type AccountSession,
  type ContextTemplates,
  type OrderErrorKey,
} from '../lib/account-subscription'
import { PAYMENTS_OFF, orderBody, readPayments, type PaymentsLive } from '../lib/pay-live'
import { DEFAULT_PERIOD, DEFAULT_PLAN, PERIODS, findPeriod, findPlan, perMonth, price, rub, savedPercent, type PeriodId, type PlanId } from '../lib/plans'
import type { Lang } from '../i18n'

interface SubStrings {
  lang: Lang
  context: ContextTemplates
  periods: Record<PeriodId, string>
  perMonth: string
  payTo: string
  go: string
  going: string
  needAgree: string
  errors: Record<OrderErrorKey, string>
}

export interface SubscriptionView {
  snapshot: () => { plan: PlanId; period: PeriodId } | null
  load: (draft?: { plan: PlanId; period: PeriodId } | null) => Promise<void>
  reset: () => void
}

interface Reply {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

async function getJson(url: string, init?: RequestInit): Promise<Reply> {
  const res = await fetch(url, {
    cache: 'no-store',
    credentials: 'same-origin',
    ...init,
    headers: { Accept: 'application/json', ...init?.headers },
  })
  return { ok: res.ok, status: res.status, data: await res.json().catch(() => null) }
}

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

export function initSubscription(root: HTMLElement, onSessionLost: () => void): SubscriptionView {
  const raw = root.querySelector('[data-sub-strings]')?.textContent
  if (!raw) return { load: async () => {}, reset: () => {}, snapshot: () => null }
  const s = JSON.parse(raw) as SubStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)

  const loading = q('[data-sub-loading]')
  const failed = q('[data-sub-failed]')
  const body = q('[data-sub-body]')
  const contextEl = q('[data-sub-context]')
  const lockedNote = q('[data-sub-locked]')
  const paytoEl = q('[data-sub-payto]')
  const methodsBox = q('[data-sub-methods]')
  const offBox = q('[data-sub-off]')
  const termsBox = q('[data-sub-terms]')
  const bar = q('[data-sub-bar]')
  const summaryEl = q('[data-sub-summary]')
  const agree = q<HTMLInputElement>('[data-sub-agree]')
  const errorEl = q('[data-sub-error]')
  const payBtn = q<HTMLButtonElement>('[data-sub-pay]')
  const payText = q('[data-sub-pay-text]')
  const planInputs = [...root.querySelectorAll<HTMLInputElement>('input[name="sub-plan"]')]
  const periodInputs = [...root.querySelectorAll<HTMLInputElement>('input[name="sub-period"]')]
  const methodInputs = [...root.querySelectorAll<HTMLInputElement>('input[name="sub-method"]')]

  let session: AccountSession | null = null
  let live: PaymentsLive = PAYMENTS_OFF
  let plan: PlanId = DEFAULT_PLAN
  let period: PeriodId = DEFAULT_PERIOD
  let busy = false
  /** Номер загрузки: ответ устаревшего запроса (выход, повторная загрузка) ничего не рисует. */
  let run = 0

  const setError = (message: string) => {
    if (errorEl) errorEl.textContent = message
    show(errorEl, message !== '')
  }

  const showState = (state: 'loading' | 'failed' | 'body') => {
    show(loading, state === 'loading')
    show(failed, state === 'failed')
    show(body, state === 'body')
  }

  /** Номер выбранного способа; выбора нет (сервер не открыл ни одного) — `undefined`, заказ не отправляем. */
  const methodId = (): number | undefined => {
    const key = methodInputs.find((i) => i.checked)?.value
    return live.methods.find((m) => m.key === key)?.id
  }

  // ---- отрисовка ----

  function render(): void {
    const now = Date.now()
    const status = session?.deep ?? NO_DEEP
    const current = findPlan(plan)
    const currentPeriod = findPeriod(period)

    if (contextEl) contextEl.textContent = contextLine(status, now, s.lang, s.context)

    for (const input of planInputs) {
      const locked = isPlanLocked(input.value as PlanId, status, now)
      input.disabled = busy || locked
      input.checked = input.value === plan
      const label = input.closest('label')
      if (!label) continue
      if (locked) label.setAttribute('aria-disabled', 'true')
      else label.removeAttribute('aria-disabled')
    }
    show(lockedNote, hasLockedPlans(status, now))

    for (const input of periodInputs) {
      input.checked = input.value === period
      input.disabled = busy
    }
    for (const input of methodInputs) input.disabled = busy || !live.methods.some(method => method.key === input.value)
    if (agree) agree.disabled = busy
    for (const p of PERIODS) {
      const saved = savedPercent(current, p)
      const set = (selector: string, text: string) => {
        const el = q(selector)
        if (el) el.textContent = text
      }
      set(`[data-period-price="${p.id}"]`, rub(price(current, p)))
      set(`[data-period-per="${p.id}"]`, s.perMonth.replace('{price}', rub(perMonth(current, p))))
      set(`[data-period-save="${p.id}"]`, `−${saved} %`)
      show(q(`[data-period-save="${p.id}"]`), saved > 0)
    }

    if (paytoEl) {
      paytoEl.replaceChildren()
      const [before, after = ''] = s.payTo.split('{u}')
      const nick = document.createElement('b')
      nick.textContent = `@${session?.username ?? ''}`
      paytoEl.append(before, nick, after)
    }

    show(methodsBox, live.enabled)
    show(termsBox, live.enabled)
    show(bar, live.enabled)
    show(offBox, !live.enabled)
    if (summaryEl) summaryEl.textContent = summaryLine(current, currentPeriod, s.periods[currentPeriod.id])
    if (payText) payText.textContent = busy ? s.going : payLabel(s.go, current, currentPeriod)
    if (payBtn) {
      payBtn.disabled = busy || !agree?.checked || methodId() === undefined
      payBtn.title = agree?.checked ? '' : s.needAgree
    }
  }

  /** Способы, которые открыл сервер; первый доступный выбран сразу, как на /pay. */
  function setupMethods(): void {
    const ids = new Set<string>(live.methods.map((m) => m.key))
    root.querySelectorAll<HTMLElement>('[data-method]').forEach((el) => (el.hidden = !ids.has(el.dataset.method ?? '')))
    const first = methodInputs.find((i) => ids.has(i.value))
    methodInputs.forEach((i) => (i.checked = i === first))
  }

  // ---- выбор ----

  planInputs.forEach((input) =>
    input.addEventListener('change', () => {
      plan = input.value as PlanId
      setError('')
      render()
    }),
  )
  periodInputs.forEach((input) =>
    input.addEventListener('change', () => {
      period = input.value as PeriodId
      setError('')
      render()
    }),
  )
  agree?.addEventListener('change', render)

  // ---- заказ ----

  payBtn?.addEventListener('click', async () => {
    const method = methodId()
    if (busy || !session || !live.enabled || !agree?.checked || method === undefined) return
    busy = true
    setError('')
    render()
    const me = run
    const body = orderBody({ username: session.username, plan, period, method, lang: s.lang })
    try {
      const res = await getJson('/api/pay/orders', { method: 'POST', body, headers: { 'Content-Type': 'application/json' } })
      if (me !== run) return
      const url = res.ok && res.data && typeof res.data === 'object' ? (res.data as { url?: unknown }).url : null
      if (typeof url === 'string' && url.startsWith('https://')) {
        location.assign(url)
        return
      }
      const key = orderErrorKey(errorCode(res.data))
      busy = false
      setError(s.errors[key])
      // гонка: подписка поменялась, пока вкладка была открыта — перечитываем, чтобы закрытые тарифы закрылись
      if (key === 'plan_lower') await refreshSession(me)
    } catch (err) {
      if (me !== run) return
      console.warn('account: заказ не создан', err)
      busy = false
      if (me === run) setError(s.errors.generic)
    }
    if (me === run) render()
  })

  // ---- загрузка ----

  async function refreshSession(me: number): Promise<void> {
    try {
      const res = await getJson('/api/web/me')
      if (me !== run || !res.ok) return
      const next = readAccountSession(res.data)
      if (next) session = next
      plan = allowedPlan(plan, session?.deep ?? NO_DEEP, Date.now())
    } catch (err) {
      console.warn('account: подписку не перечитали', err)
    }
  }

  let waiting: ReturnType<SubscriptionView['snapshot']> = null
  async function load(draft = waiting): Promise<void> {
    waiting = draft
    const me = ++run
    showState('loading')
    try {
      const [meRes, config] = await Promise.all([
        getJson('/api/web/me'),
        // нет ответа от /api/config — оплата остаётся выключенной, как на /pay
        getJson('/api/config').catch((err: unknown) => {
          console.warn('account: /api/config недоступен — оплата остаётся выключенной', err)
          return null
        }),
      ])
      if (me !== run) return
      if (!meRes.ok && apiErrorKind(meRes.status, meRes.data) === 'unauthorized') return onSessionLost()
      const info = meRes.ok ? readAccountSession(meRes.data) : null
      if (!info) throw new Error(`me: ${meRes.status}`)
      session = info
      live = readPayments(config?.ok ? config.data : null)
      plan = startingPlan(session.deep, Date.now())
      if (draft) {
        if (!isPlanLocked(draft.plan, session.deep, Date.now())) plan = draft.plan
        period = draft.period
      }
      waiting = null
      busy = false
      setupMethods()
      render()
      showState('body')
    } catch (err) {
      if (me !== run) return
      console.warn('account: подписка не загрузилась', err)
      showState('failed')
    }
  }

  q('[data-sub-retry]')?.addEventListener('click', () => void load())

  /** Сессии нет: из памяти уходит всё, что относилось к прошлому человеку. */
  function reset(): void {
    run++
    waiting = null
    session = null
    live = PAYMENTS_OFF
    plan = DEFAULT_PLAN
    period = DEFAULT_PERIOD
    busy = false
    if (agree) agree.checked = false
    for (const input of [...planInputs, ...periodInputs, ...methodInputs]) input.checked = false
    if (contextEl) contextEl.textContent = ''
    paytoEl?.replaceChildren()
    if (summaryEl) summaryEl.textContent = ''
    setError('')
    showState('loading')
  }

  return { load, reset, snapshot: () => session ? { plan, period } : waiting }
}
