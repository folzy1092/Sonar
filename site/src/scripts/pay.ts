// Живая часть /pay: выбор из `?plan=&period=&u=`, пересчёт цен с анимацией, адрес страницы в такт выбору
// (ссылкой можно поделиться), шторка сводки на телефоне. Логика цен — `lib/plans.ts` (покрыта тестами).
import { dayLabel, fillDate } from '../lib/account'
import { allowedPlan, isPlanLocked, readAccountSession, type AccountSession } from '../lib/account-subscription'
import { readWho } from '../lib/header-session'
import { blockReason, ownStatus, type BlockReason } from '../lib/pay-block'
import type { Lang } from '../i18n'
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
  orderBody,
  orderFromQuery,
  pickUsername,
  pollOrder,
  readOrder,
  readPayments,
  type OrderView,
  type PaymentsLive,
} from '../lib/pay-live'
import { ownPromo, promoBody, promosEnabled, PromoPreview, readPromoQuote } from '../lib/pay-promo'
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
  /** «У тебя {plan} до {date}: тариф ниже откроется, когда она кончится» */
  lower: string
  /** Подпись под тарифами, когда часть из них закрыта. */
  lockedNote: string
  promo: { pending: string; applied: string; invalid: string; retry: string; reapply: string }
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
    login: string
  }
  locale: string
}

function escapeHtml(s: string): string {
  return s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`)
}

function setText(root: HTMLElement, selector: string, text: string): void {
  root.querySelectorAll<HTMLElement>(selector).forEach((el) => (el.textContent = text))
}

async function checkoutKey(kind: 'form' | 'order', value: string) {
  const bytes = new TextEncoder().encode(value)
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  return 'sonar.checkout.' + kind + '.' + Array.from(digest, n => n.toString(16).padStart(2, '0')).join('')
}

// Удаляем только завершённую попытку. Поздняя проверка старого заказа
// не должна снять ограничение с новой попытки по тем же параметрам.
async function finishCheckout(order: string) {
  try {
    const receipt = await checkoutKey('order', order)
    const raw = sessionStorage.getItem(receipt)
    if (!raw) return
    const { key, id } = JSON.parse(raw)
    if (typeof key === 'string' && key.startsWith('sonar.checkout.form.') && sessionStorage.getItem(key) === id) {
      sessionStorage.removeItem(key)
    }
    sessionStorage.removeItem(receipt)
  } catch { /* хранилище недоступно */ }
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
  // вошедший и его подписка (`GET /api/web/me`); без cookie или без ответа — null, тарифы не закрываем
  let viewer: AccountSession | null = null
  const lockedNote = root.querySelector<HTMLElement>('[data-pay-locked]')

  const render = () => {
    // свои тарифы ниже идущей подписки закрыты; ник в поле чужой или пустой — открыто всё
    const status = ownStatus(sel.username, viewer)
    const now = Date.now()
    let anyLocked = false
    for (const input of planInputs) {
      const locked = isPlanLocked(input.value as PlanId, status, now)
      anyLocked ||= locked
      input.disabled = locked
      const label = input.closest('label')
      if (locked) label?.setAttribute('aria-disabled', 'true')
      else label?.removeAttribute('aria-disabled')
    }
    if (lockedNote) lockedNote.hidden = !anyLocked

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
    const query = new URLSearchParams(payQuery(shown))
    if (order) query.set('order', order)
    history.replaceState(history.state, '', `${location.pathname}?${query}${location.hash}`)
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
  let viewerGeneration = 0
  const refreshViewer = (initial: boolean): void => {
    const generation = ++viewerGeneration
    void loadViewer().then((who) => {
      if (generation !== viewerGeneration) return
      viewer = who
      // выбор подменяем один раз — когда пришёл ответ и в поле свой ник; дальше выбор не трогаем (причина видна под кнопкой)
      if (initial) sel = { ...sel, plan: allowedPlan(sel.plan, ownStatus(sel.username, viewer), Date.now()) }
      render()
      root.dispatchEvent(new CustomEvent('pay:viewer'))
    })
  }
  refreshViewer(true)
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') refreshViewer(false)
  })
  void initLive(root, strings, () => sel, () => viewer, order)
}

/** Кто вошёл и какая у него подписка. Cookie нет — не спрашиваем; 401 и сбой — тихо «не вошёл». */
async function loadViewer(): Promise<AccountSession | null> {
  if (!readWho(document.cookie)) return null
  try {
    const { ok, data } = await getJson('/api/web/me')
    return ok ? readAccountSession(data) : null
  } catch (err) {
    console.warn('pay: /api/web/me недоступен — подписку не проверяем заранее', err)
    return null
  }
}

// ---- живая оплата (lib/pay-live.ts) ----

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

async function getJson(url: string, init?: RequestInit): Promise<{ ok: boolean; status: number; data: unknown }> {
  const res = await fetch(url, { cache: 'no-store', ...init, headers: { Accept: 'application/json', ...init?.headers } })
  return { ok: res.ok, status: res.status, data: await res.json().catch(() => null) }
}

async function initLive(
  root: HTMLElement,
  strings: PayStrings,
  selection: () => PaySelection,
  viewer: () => AccountSession | null,
  order: string,
): Promise<void> {
  if (order) {
    // Не подставляем в старый заказ цену из формы нового заказа.
    show(root.querySelector('[data-pay-form]'), false)
    show(root.querySelector('[data-sum]'), false)
    show(root.querySelector('[data-pay-return]'), true)
    const retry = root.querySelector<HTMLButtonElement>('[data-pay-recheck]')
    retry?.addEventListener('click', () => void watchOrder(root, strings, order, retry))
    void watchOrder(root, strings, order, retry)
  }
  let live: PaymentsLive
  let promoEnabled = false
  try {
    const response = await getJson('/api/config')
    const config = response.ok ? response.data : null
    live = readPayments(config)
    promoEnabled = promosEnabled(config)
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
  if (!order) enableForm(root, strings, live, selection, viewer, promoEnabled)
}

function enableForm(
  root: HTMLElement,
  strings: PayStrings,
  live: PaymentsLive,
  selection: () => PaySelection,
  viewer: () => AccountSession | null,
  promoEnabled: boolean,
): void {
  const box = root.querySelector<HTMLElement>('[data-pay-methods]')
  const btn = root.querySelector<HTMLButtonElement>('[data-pay-btn]')
  const btnText = root.querySelector<HTMLElement>('[data-pay-btn-text]')
  const agree = root.querySelector<HTMLInputElement>('[data-agree]')
  const error = root.querySelector<HTMLElement>('[data-pay-error]')
  const reasonEl = root.querySelector<HTMLElement>('[data-pay-reason]')
  const methodRow = root.querySelector<HTMLElement>('[data-sum-method]')
  const ids = new Map<string, number>(live.methods.map((m) => [m.key, m.id]))
  root.querySelectorAll<HTMLElement>('[data-method]').forEach((el) => (el.hidden = !ids.has(el.dataset.method ?? '')))
  const radios = [...root.querySelectorAll<HTMLInputElement>('input[name="method"]')].filter((i) => ids.has(i.value))
  // первый доступный способ выбран сразу; ни одного нет — выбора нет, кнопка неактивна
  radios.forEach(input => { input.disabled = false })
  if (radios[0]) radios[0].checked = true
  show(box, true)
  show(root.querySelector('[data-pay-soon]'), false)
  if (agree) agree.disabled = false
  show(root.querySelector('[data-pay-agree]'), true)
  show(root.querySelector('[data-pay-review]'), true)
  if (btnText) btnText.textContent = strings.go

  const current = () => radios.find((i) => i.checked)?.value ?? ''
  let busy = false
  const promo = new PromoPreview()
  const promoGroup = root.querySelector<HTMLElement>('[data-promo-group]')
  const promoInput = root.querySelector<HTMLInputElement>('[data-promo-input]')
  const apply = root.querySelector<HTMLButtonElement>('[data-promo-apply]')
  const clear = root.querySelector<HTMLButtonElement>('[data-promo-clear]')
  const promoStatus = root.querySelector<HTMLElement>('[data-promo-status]')
  let promoMessage = ''
  let promoKey = ''
  let shownPromo = false
  // В хранилище вкладки остаются только случайный номер и отпечаток параметров,
  // без адреса кассы, ника, суммы и промокода. Изменение языка не меняет попытку.
  const ordinaryAttempts = new Map<string, string>()
  async function ordinaryAttempt(username: string, plan: string, period: string, method: number) {
    const key = await checkoutKey('form', JSON.stringify([username.toLowerCase(), plan, period, method]))
    let id = ordinaryAttempts.get(key)
    try { id ??= sessionStorage.getItem(key) ?? undefined } catch { /* доступна память страницы */ }
    id ??= crypto.randomUUID()
    ordinaryAttempts.set(key, id)
    try { sessionStorage.setItem(key, id) } catch { /* см. выше */ }
    return { key, id }
  }
  let attemptKey = ''
  let attemptId = ''
  let frozen: HTMLInputElement[] = []
  function freezeForm(): void {
    frozen = [...root.querySelectorAll<HTMLInputElement>('input')].filter((input) => !input.disabled)
    frozen.forEach((input) => { input.disabled = true })
  }
  function thawForm(): void {
    frozen.forEach((input) => { input.disabled = false })
    frozen = []
  }
  const code = () => promoInput?.value.trim() ?? ''
  const eligible = () => promoEnabled && ownPromo(selection().username, viewer()?.username ?? null)
  const request = () => ({ ...selection(), method: ids.get(current())!, lang: strings.locale })
  function renderPromo(): void {
    const allowed = eligible()
    show(promoGroup, allowed)
    if (!allowed && promoInput) promoInput.value = ''
    const key = allowed ? JSON.stringify([request(), code(), viewer()?.username]) : ''
    if (promoKey !== key) {
      promoKey = key
      attemptKey = ''
      attemptId = ''
      promoMessage = ''
      promo.update(key)
    }
    const quote = promo.quote
    if (quote || shownPromo) {
      const total = quote?.amount ?? price(findPlan(selection().plan), findPeriod(selection().period))
      root.querySelectorAll<HTMLElement>('[data-sum-total]').forEach((el) => {
        el.dataset.value = String(total)
        el.textContent = rub(total)
      })
    }
    shownPromo = !!quote
    root.querySelectorAll<HTMLElement>('[data-promo-breakdown]').forEach((el) => show(el, !!quote))
    if (quote) {
      setText(root, '[data-promo-base]', rub(quote.list_amount))
      setText(root, '[data-promo-discount]', '−' + rub(quote.discount))
    }
    if (promoStatus) {
      const message = promo.pending ? strings.promo.pending : quote ? strings.promo.applied :
        promoMessage || (code() ? strings.promo.reapply : '')
      if (promoStatus.textContent !== message) promoStatus.textContent = message
    }
    if (apply) apply.disabled = busy || !allowed || !code() || promo.pending || ids.get(current()) === undefined || !!quote
    if (clear) clear.disabled = busy || !code()
    if (promoInput) promoInput.disabled = busy
  }

  async function applyPromo(): Promise<void> {
    if (busy || !eligible() || !code() || promo.pending || promo.quote || ids.get(current()) === undefined) return
    const generation = promo.begin()
    const body = promoBody(request(), code())
    promoMessage = ''
    sync()
    let quote: ReturnType<typeof readPromoQuote> = null
    let message = strings.promo.invalid
    try {
      const { ok, data } = await getJson('/api/web/pay/promo/quote', {
        method: 'POST', credentials: 'same-origin', body,
        headers: { 'Content-Type': 'application/json' }, signal: AbortSignal.timeout(10_000),
      })
      if (ok) quote = readPromoQuote(data)
    } catch {
      message = strings.promo.retry
    }
    if (!promo.finish(generation, quote)) return
    promoMessage = message
    sync()
  }
  apply?.addEventListener('click', () => void applyPromo())
  promoInput?.addEventListener('keydown', (event) => {
    if (event.key === 'Enter') { event.preventDefault(); void applyPromo() }
  })
  clear?.addEventListener('click', () => {
    if (busy || !promoInput) return
    promoInput.value = ''
    promo.invalidate()
    promoMessage = ''
    sync()
    promoInput.focus()
  })
  const reasonOf = (): BlockReason | null => {
    const sel = selection()
    return blockReason({ username: sel.username, agreed: !!agree?.checked, plan: sel.plan, viewer: viewer(), now: Date.now() })
  }
  const reasonText = (r: BlockReason): string => {
    if (r.kind === 'user') return strings.needUser
    if (r.kind === 'agree') return strings.needAgree
    return strings.lower.replace('{plan}', findPlan(r.plan).name).replace('{date}', dayLabel(r.until, strings.locale as Lang))
  }
  const sync = () => {
    renderPromo()
    if (methodRow) methodRow.textContent = strings.methods[current()] ?? ''
    const method = ids.get(current())
    const sel = selection()
    const total = promo.quote?.amount ?? price(findPlan(sel.plan), findPeriod(sel.period))
    setText(root, '[data-review-total]', rub(total))
    setText(root, '[data-review-selection]', [strings.plans[sel.plan].name, strings.periods[sel.period].short,
      strings.methods[current()]].filter(Boolean).join(' · '))
    setText(root, '[data-review-account]', sel.username ? strings.payTo.replace('{u}', '@' + sel.username) : strings.noUser)
    const reason = reasonOf()
    if (btn) btn.disabled = busy || reason !== null || method === undefined || (!!code() && !promo.quote)
    // причина видна под кнопкой (на телефоне title не показывается); во время отправки её нет
    const text = busy ? '' : reason ? reasonText(reason) : code() && !promo.quote ? strings.promo.reapply : ''
    // строка всегда в DOM, текст пишем только при смене: читалка не повторяет его на каждую букву ника
    if (reasonEl && reasonEl.textContent !== text) reasonEl.textContent = text
  }
  radios.forEach((i) => i.addEventListener('change', sync))
  agree?.addEventListener('change', sync)
  root.addEventListener('input', sync)
  root.addEventListener('change', sync)
  root.addEventListener('pay:viewer', sync)
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible' && !busy) {
      promo.invalidate()
      sync()
    }
  })
  window.addEventListener('pageshow', (event) => {
    if (event.persisted) {
      busy = false
      thawForm()
      promo.invalidate()
      if (btnText) btnText.textContent = strings.go
      sync()
    }
  })
  sync()

  btn?.addEventListener('click', async () => {
    const sel = selection()
    const method = ids.get(current())
    if (busy || reasonOf() !== null || method === undefined || (!!code() && !promo.quote)) return
    const quote = promo.quote
    const promoCode = code()
    busy = true
    freezeForm()
    show(error, false)
    if (btnText) btnText.textContent = strings.going
    sync()
    const lang = strings.locale
    const req = { username: sel.username, plan: sel.plan, period: sel.period, method, lang }
    try {
      const attempt = quote ? null : await ordinaryAttempt(req.username, req.plan, req.period, req.method)
      let body = orderBody(req)
      if (quote) {
        const base = promoBody(req, promoCode, quote)
        if (base !== attemptKey) {
          attemptKey = base
          attemptId = quote.request_id ?? crypto.randomUUID()
        }
        body = JSON.stringify({ ...JSON.parse(base), request_id: attemptId })
      } else {
        // Если ответ потерялся после создания заказа, повторяем ту же попытку.
        // Промокод имеет собственный request_id и отдельный обработчик.
        body = JSON.stringify({ ...JSON.parse(body), checkout_id: attempt?.id })
      }
      const { ok, status, data } = await getJson(quote ? '/api/web/pay/promo/orders' : '/api/pay/orders', { method: 'POST', credentials: 'same-origin', body, headers: { 'Content-Type': 'application/json' } })
      const url = ok && data && typeof data === 'object' ? (data as { url?: unknown }).url : null
      if (typeof url === 'string' && url.startsWith('https://')) {
        const order = (data as { order_id?: unknown }).order_id
        if (attempt && typeof order === 'string' && orderFromQuery('?order=' + order) === order) {
          try {
            sessionStorage.setItem(await checkoutKey('order', order), JSON.stringify(attempt))
          } catch { /* переход к кассе доступен и без хранилища */ }
        }
        location.assign(url)
        return
      }
      const code = (data as { error?: { code?: string } } | null)?.error?.code ?? ''
      // An unknown provider result may already have reserved a code. Keep the
      // confirmed quote and attempt ID on transport/5xx/pending errors so the
      // next click repeats the same request instead of creating another invoice.
      // Включая тайм-аут кассы после отправки запроса. Новый номер выдаётся
      // только после проверки конечного состояния заказа.
      if (attempt && code === 'provider_error') return fail(strings.errors.checkout_uncertain)
      const uncertain = status >= 500 || code === 'promo_pending' || ok
      if (quote && !uncertain) {
        promo.invalidate()
        promoMessage = strings.promo.reapply
      }
      fail(strings.errors[code] ?? (quote && !uncertain ? strings.promo.invalid : strings.errors.generic))
    } catch (err) {
      console.warn('pay: заказ не создан', err)
      fail(strings.errors.generic)
    }
  })

  function fail(text: string): void {
    busy = false
    thawForm()
    if (error) error.textContent = text
    show(error, true)
    if (btnText) btnText.textContent = strings.go
    sync()
  }
}

function resultText(strings: PayStrings, view: OrderView): string {
  if (view.state === 'paid') {
    if (!view.until) return strings.result.paidNoDate.replace('{u}', view.username)
    const date = new Date(view.until).toLocaleDateString(strings.locale, { day: 'numeric', month: 'long', year: 'numeric' })
    return fillDate(strings.result.paid.replace('{u}', view.username), date)
  }
  return strings.result[view.state]
}

function showResult(box: HTMLElement, state: string, text: string): void {
  box.dataset.state = state
  box.textContent = text
  box.hidden = false
}

/** Вернулись с формы Platega (`?order=`): показываем статус и опрашиваем, пока не решится. */
async function watchOrder(root: HTMLElement, strings: PayStrings, order: string, retry: HTMLButtonElement | null): Promise<void> {
  const box = root.querySelector<HTMLElement>('[data-pay-result]')
  if (!box || retry?.disabled) return
  if (retry) retry.disabled = true
  const again = root.querySelector<HTMLElement>('[data-pay-new]')
  const login = root.querySelector<HTMLElement>('[data-pay-login]')
  show(again, false)
  show(login, false)
  show(retry, false)
  showResult(box, 'pending', strings.result.pending)
  try {
    let needsLogin = false
    const view = await pollOrder(async () => {
      const { ok, status, data } = await getJson(`/api/pay/orders/${encodeURIComponent(order)}`, {
        signal: AbortSignal.timeout(10_000), credentials: 'same-origin',
      })
      if (!ok && (status === 401 || status === 403 || status === 404)) {
        needsLogin = true
        // Stop polling; don't disclose an order's status without a session.
        return { state: 'support', username: '', until: null }
      }
      return ok ? readOrder(data) : null
    })
    if (needsLogin) {
      show(login, true)
      showResult(box, 'support', strings.result.login)
      show(retry, true)
      return
    }
    if (view && view.state !== 'pending') {
      if (view.state !== 'support') await finishCheckout(order)
      show(again, view.state !== 'support')
      show(retry, view.state === 'failed' || view.state === 'support')
      showResult(box, view.state, resultText(strings, view).replace('{order}', order))
      return
    }
    const text = view ? strings.result.slow + ' #' + order : strings.result.unknown.replace('{order}', order)
    showResult(box, view ? 'pending' : 'support', text)
    show(retry, true)
  } finally {
    if (retry) retry.disabled = false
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
