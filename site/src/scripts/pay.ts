// Живая часть /pay: выбор из `?plan=&period=&u=`, пересчёт цен с анимацией, адрес страницы в такт выбору
// (ссылкой можно поделиться), шторка сводки на телефоне. Логика цен — `lib/plans.ts` (покрыта тестами).
import {
  PERIODS,
  findPeriod,
  findPlan,
  normalizeUsername,
  parsePayQuery,
  payQuery,
  perMonth,
  price,
  rub,
  savedPercent,
  type PaySelection,
  type PeriodId,
  type PlanId,
} from '../lib/plans'
import {
  POLL_MS,
  POLL_TRIES,
  orderBody,
  orderFromQuery,
  pickUsername,
  readOrder,
  readPayments,
  type OrderView,
  type PaymentsLive,
} from '../lib/pay-live'
import { tweenNumber } from './count'

interface PayStrings {
  plans: Record<PlanId, { name: string }>
  periods: Record<PeriodId, { short: string; title: string }>
  payTo: string
  noUser: string
  perMonth: string
  methods: Record<string, string>
  go: string
  going: string
  needUser: string
  needAgree: string
  errors: Record<string, string>
  result: {
    paid: string
    paidNoDate: string
    pending: string
    slow: string
    failed: string
    returned: string
    support: string
    unknown: string
  }
  locale: string
}

function escapeHtml(s: string): string {
  return s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`)
}

function setText(root: HTMLElement, selector: string, text: string): void {
  root.querySelectorAll<HTMLElement>(selector).forEach((el) => (el.textContent = text))
}

export function initPay(root: HTMLElement): void {
  const stringsEl = root.querySelector('[data-pay-strings]')
  if (!stringsEl?.textContent) return
  const strings = JSON.parse(stringsEl.textContent) as PayStrings
  const userInput = root.querySelector<HTMLInputElement>('[data-user]')
  const seg = root.querySelector<HTMLElement>('[data-seg]')
  const planInputs = [...root.querySelectorAll<HTMLInputElement>('input[name="plan"]')]
  const periodInputs = [...root.querySelectorAll<HTMLInputElement>('input[name="period"]')]

  // ник: из адреса (`?u=`), иначе из профиля — cookie `sonar_who` у вошедшего в кабинет
  let sel: PaySelection = { ...parsePayQuery(location.search), username: pickUsername(location.search, document.cookie) }
  // ник из cookie в адрес не пишем: ссылку перешлют, и у друга в поле окажется чужой аккаунт; ввёл руками или пришёл из ?u= — пишем
  let nickInUrl = sel.username !== '' && sel.username === parsePayQuery(location.search).username
  // до первого render: он переписывает адрес по выбору, и `?order=` (возврат с формы оплаты) пропал бы
  const order = orderFromQuery(location.search)

  const render = () => {
    const plan = findPlan(sel.plan)
    const period = findPeriod(sel.period)
    planInputs.forEach((input, i) => {
      input.checked = input.value === plan.id
      if (input.checked) seg?.style.setProperty('--idx', String(i))
    })
    periodInputs.forEach((input) => (input.checked = input.value === period.id))

    for (const p of PERIODS) {
      const total = price(plan, p)
      const saved = savedPercent(plan, p)
      const priceEl = root.querySelector<HTMLElement>(`[data-period-price="${p.id}"]`)
      if (priceEl) tweenNumber(priceEl, total, rub)
      setText(root, `[data-period-per="${p.id}"]`, strings.perMonth.replace('{price}', rub(perMonth(plan, p))))
      const saveEl = root.querySelector<HTMLElement>(`[data-period-save="${p.id}"]`)
      if (saveEl) {
        saveEl.hidden = saved === 0
        saveEl.textContent = `−${saved} %`
      }
    }

    setText(root, '[data-sum-name]', strings.plans[plan.id].name)
    setText(root, '[data-sum-title]', strings.periods[period.id].title)
    setText(root, '[data-sum-short]', strings.periods[period.id].short)
    root.querySelectorAll<HTMLElement>('[data-sum-total]').forEach((el) => tweenNumber(el, price(plan, period), rub))
    const userEl = root.querySelector<HTMLElement>('[data-sum-user]')
    if (userEl) {
      userEl.innerHTML = sel.username
        ? escapeHtml(strings.payTo).replace('{u}', `<b>@${escapeHtml(sel.username)}</b>`)
        : escapeHtml(strings.noUser)
    }
    const shown = nickInUrl ? sel : { ...sel, username: '' }
    history.replaceState(history.state, '', `${location.pathname}${payQuery(shown)}${location.hash}`)
  }

  planInputs.forEach((input) =>
    input.addEventListener('change', () => {
      sel = { ...sel, plan: input.value as PlanId }
      render()
    }),
  )
  periodInputs.forEach((input) =>
    input.addEventListener('change', () => {
      sel = { ...sel, period: input.value as PeriodId }
      render()
    }),
  )

  if (userInput) {
    userInput.value = sel.username
    const ok = root.querySelector<HTMLElement>('[data-hint-ok]')
    const bad = root.querySelector<HTMLElement>('[data-hint-bad]')
    // подсказки по тексту в поле; вызывается и при старте (подставленный ник), и на каждый ввод
    const refreshHints = (): string => {
      const raw = userInput.value.trim().replace(/^@+/, '')
      const username = normalizeUsername(raw)
      const invalid = raw.length > 0 && !username
      userInput.setAttribute('aria-invalid', String(invalid))
      if (ok) ok.hidden = invalid
      if (bad) bad.hidden = !invalid
      return username
    }
    userInput.addEventListener('input', () => {
      nickInUrl = true
      sel = { ...sel, username: refreshHints() }
      render()
    })
    refreshHints()
  }

  initSheet(root)
  render()
  void initLive(root, strings, () => sel, order)
}

// ---- живая оплата (lib/pay-live.ts) ----

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

async function getJson(url: string, init?: RequestInit): Promise<{ ok: boolean; data: unknown }> {
  const res = await fetch(url, { cache: 'no-store', ...init, headers: { Accept: 'application/json', ...init?.headers } })
  return { ok: res.ok, data: await res.json().catch(() => null) }
}

async function initLive(root: HTMLElement, strings: PayStrings, selection: () => PaySelection, order: string): Promise<void> {
  if (order) void watchOrder(root, strings, order)
  let live: PaymentsLive
  try {
    live = readPayments((await getJson('/api/config')).data)
  } catch (err) {
    console.warn('pay: /api/config недоступен — оплата остаётся выключенной', err)
    return
  }
  if (!live.enabled) return
  // пределы бесплатного действуют только при включённой оплате — тогда и называем их цифрами (блок FreeTier)
  show(document.querySelector<HTMLElement>('[data-free-note]'), true)
  document.querySelectorAll<HTMLElement>('[data-free-limit]').forEach((el) => {
    el.hidden = false
    const plain = el.parentElement?.querySelector<HTMLElement>('[data-free-plain]')
    if (plain) plain.hidden = true
  })
  enableForm(root, strings, live, selection)
}

function enableForm(root: HTMLElement, strings: PayStrings, live: PaymentsLive, selection: () => PaySelection): void {
  const box = root.querySelector<HTMLElement>('[data-pay-methods]')
  const btn = root.querySelector<HTMLButtonElement>('[data-pay-btn]')
  const btnText = root.querySelector<HTMLElement>('[data-pay-btn-text]')
  const agree = root.querySelector<HTMLInputElement>('[data-agree]')
  const error = root.querySelector<HTMLElement>('[data-pay-error]')
  const methodRow = root.querySelector<HTMLElement>('[data-sum-method]')
  const ids = new Map<string, number>(live.methods.map((m) => [m.key, m.id]))
  root.querySelectorAll<HTMLElement>('[data-method]').forEach((el) => (el.hidden = !ids.has(el.dataset.method ?? '')))
  const radios = [...root.querySelectorAll<HTMLInputElement>('input[name="method"]')].filter((i) => ids.has(i.value))
  // первый доступный способ выбран сразу; ни одного нет — выбора нет, кнопка неактивна
  if (radios[0]) radios[0].checked = true
  show(box, true)
  show(root.querySelector('[data-pay-soon]'), false)
  show(root.querySelector('[data-pay-agree]'), true)
  if (btnText) btnText.textContent = strings.go

  const current = () => radios.find((i) => i.checked)?.value ?? ''
  let busy = false
  const sync = () => {
    if (methodRow) methodRow.textContent = strings.methods[current()] ?? ''
    const sel = selection()
    const method = ids.get(current())
    if (btn) btn.disabled = busy || !sel.username || !agree?.checked || method === undefined
    if (btn) btn.title = !sel.username ? strings.needUser : !agree?.checked ? strings.needAgree : ''
  }
  radios.forEach((i) => i.addEventListener('change', sync))
  agree?.addEventListener('change', sync)
  root.addEventListener('input', sync)
  root.addEventListener('change', sync)
  sync()

  btn?.addEventListener('click', async () => {
    const sel = selection()
    const method = ids.get(current())
    if (busy || !sel.username || !agree?.checked || method === undefined) return
    busy = true
    show(error, false)
    if (btnText) btnText.textContent = strings.going
    sync()
    const lang = strings.locale
    const body = orderBody({ username: sel.username, plan: sel.plan, period: sel.period, method, lang })
    try {
      const { ok, data } = await getJson('/api/pay/orders', { method: 'POST', body, headers: { 'Content-Type': 'application/json' } })
      const url = ok && data && typeof data === 'object' ? (data as { url?: unknown }).url : null
      if (typeof url === 'string' && url.startsWith('https://')) {
        location.assign(url)
        return
      }
      const code = (data as { error?: { code?: string } } | null)?.error?.code ?? ''
      fail(strings.errors[code] ?? strings.errors.generic)
    } catch (err) {
      console.warn('pay: заказ не создан', err)
      fail(strings.errors.generic)
    }
  })

  function fail(text: string): void {
    busy = false
    if (error) error.textContent = text
    show(error, true)
    if (btnText) btnText.textContent = strings.go
    sync()
  }
}

function resultText(strings: PayStrings, view: OrderView, slow: boolean): string {
  if (view.state === 'paid') {
    if (!view.until) return strings.result.paidNoDate.replace('{u}', view.username)
    const date = new Date(view.until).toLocaleDateString(strings.locale, { day: 'numeric', month: 'long', year: 'numeric' })
    return strings.result.paid.replace('{u}', view.username).replace('{date}', date)
  }
  if (view.state === 'pending') return slow ? strings.result.slow : strings.result.pending
  return strings.result[view.state]
}

function showResult(box: HTMLElement, state: string, text: string): void {
  box.dataset.state = state
  box.textContent = text
  box.hidden = false
}

/** Вернулись с формы Platega (`?order=`): показываем статус и опрашиваем, пока не решится. */
async function watchOrder(root: HTMLElement, strings: PayStrings, order: string): Promise<void> {
  const box = root.querySelector<HTMLElement>('[data-pay-result]')
  if (!box) return
  for (let i = 0; i < POLL_TRIES; i++) {
    let view: OrderView | null = null
    try {
      const { ok, data } = await getJson(`/api/pay/orders/${encodeURIComponent(order)}`)
      view = ok ? readOrder(data) : null
    } catch (err) {
      console.warn('pay: статус заказа недоступен', err)
    }
    if (!view && i === 0) {
      // сервер не ответил или заказа нет — не молчим: человек только что заплатил и ждёт ответа
      showResult(box, 'support', strings.result.unknown.replace('{order}', order))
      return
    }
    if (view) {
      showResult(box, view.state, resultText(strings, view, i >= POLL_TRIES - 1).replace('{order}', order))
      if (view.state !== 'pending') return
    }
    await new Promise((done) => setTimeout(done, POLL_MS))
  }
}

/** Шторка сводки на телефоне: открывается и закрывается только нажатием (кнопка или фон). */
function initSheet(root: HTMLElement): void {
  const sum = root.querySelector<HTMLElement>('[data-sum]')
  const toggle = root.querySelector<HTMLButtonElement>('[data-sum-toggle]')
  const backdrop = root.querySelector<HTMLElement>('[data-sum-backdrop]')
  if (!sum || !toggle) return
  const setOpen = (open: boolean) => {
    sum.classList.toggle('is-open', open)
    backdrop?.classList.toggle('is-open', open)
    toggle.setAttribute('aria-expanded', String(open))
  }
  toggle.addEventListener('click', () => setOpen(!sum.classList.contains('is-open')))
  backdrop?.addEventListener('click', () => setOpen(false))
}
