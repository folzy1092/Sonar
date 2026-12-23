type RequestTopup = (path: string, init?: { method?: string; body?: { amount: number } }) => Promise<{
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}>

const PATH = '/profile/test-topup'
interface TopupStrings {
  lang: string
  empty: string
  invalid: string
  unverified: string
  checkFailed: string
  unknown: string
  statuses: Record<string, string>
}

export function parseTopupAmount(value: string): number | null {
  // Do not truncate fractional amounts or reinterpret exponential notation.
  if (!/^[1-9][0-9]{1,3}$/.test(value)) return null
  const amount = Number(value)
  return amount <= 1000 ? amount : null
}

function object(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? value as Record<string, unknown> : {}
}

export function readOwnerTopup(value: unknown) {
  const x = object(value)
  if (x.enabled !== true || !Number.isSafeInteger(x.balance)
    || !(x.order_id === null || typeof x.order_id === 'string')
    || !(x.status === null || typeof x.status === 'string')) return null
  const amount = typeof x.amount === 'number' && parseTopupAmount(String(x.amount)) !== null ? x.amount : null
  return { balance: x.balance as number, amount, order: x.order_id, status: x.status, canStart: x.can_start === true || (x.can_start === undefined && x.order_id === null) }
}

export function checkoutUrl(value: unknown): string | null {
  const url = object(value).url
  if (typeof url !== 'string') return null
  try {
    const parsed = new URL(url)
    return parsed.protocol === 'https:' && !parsed.username && !parsed.password ? parsed.href : null
  } catch {
    return null
  }
}

export function initOwnerTopup(root: HTMLElement, request: RequestTopup) {
  const card = root.querySelector<HTMLElement>('[data-owner-topup]')
  const balance = card?.querySelector<HTMLElement>('[data-topup-balance]')
  const status = card?.querySelector<HTMLElement>('[data-topup-status]')
  const error = card?.querySelector<HTMLElement>('[data-topup-error]')
  const start = card?.querySelector<HTMLButtonElement>('[data-topup-start]')
  const recheck = card?.querySelector<HTMLButtonElement>('[data-topup-recheck]')
  const form = card?.querySelector<HTMLFormElement>('[data-topup-form]')
  const amount = card?.querySelector<HTMLInputElement>('[data-topup-amount]')
  const order = card?.querySelector<HTMLElement>('[data-topup-order]')
  const orderAmount = order?.querySelector<HTMLElement>('[data-topup-order-amount]')
  const raw = card?.querySelector('[data-topup-strings]')?.textContent
  if (!card || !balance || !status || !error || !start || !recheck || !form || !amount || !order || !orderAmount || !raw) return { async load() {}, reset() {} }
  const s: TopupStrings = JSON.parse(raw)
  const rub = (value: number) => value.toLocaleString(s.lang) + ' ₽'
  let epoch = 0
  let operation = 0
  let busy = false
  let allowed = false
  const enable = (value: boolean) => {
    allowed = value
    card.hidden = !value
    start.disabled = amount.disabled = !value || busy || form.hidden
    recheck.disabled = !value || busy
  }
  const alert = (message: string) => {
    error.textContent = message
    error.hidden = !message
  }
  const reset = () => {
    ++epoch
    ++operation
    busy = false
    enable(false)
    form.hidden = order.hidden = true
    amount.value = '10'
    amount.removeAttribute('aria-invalid')
    balance.textContent = status.textContent = orderAmount.textContent = ''
    alert('')
  }
  const load = async () => {
    const call = ++epoch
    try {
      const result = await request(PATH)
      if (call !== epoch) return
      const value = result.ok ? readOwnerTopup(result.data) : null
      if (!value) {
        reset()
        return
      }
      const message = value.status && Object.hasOwn(s.statuses, value.status) ? s.statuses[value.status] : ''
      status.textContent = message || s.empty
      balance.textContent = rub(value.balance)
      order.hidden = value.order === null || value.amount === null
      orderAmount.textContent = value.amount === null ? '' : rub(value.amount)
      form.hidden = !value.canStart
      recheck.hidden = value.order === null || value.canStart
      enable(true)
      alert('')
    } catch {
      if (call === epoch && allowed) {
        form.hidden = true
        recheck.hidden = false
        alert(s.checkFailed)
      }
    }
  }
  form.addEventListener('submit', async (event) => {
    event.preventDefault()
    if (!allowed || busy || form.hidden) return
    const principal = parseTopupAmount(amount.value)
    if (principal === null) {
      amount.setAttribute('aria-invalid', 'true')
      alert(s.invalid)
      amount.focus()
      return
    }
    amount.removeAttribute('aria-invalid')
    const call = epoch
    const action = ++operation
    busy = true
    enable(true)
    alert('')
    try {
      const result = await request(PATH, { method: 'POST', body: { amount: principal } })
      if (call !== epoch) return
      if (result.status === 401 || result.status === 404) {
        reset()
        return
      }
      // A server-side order may now exist, including when another tab won.
      form.hidden = true
      recheck.hidden = false
      if (result.status === 409) {
        await load() // another tab could already be waiting for payment
        return
      }
      const url = result.ok ? checkoutUrl(result.data) : null
      // A stale server may ignore the body and create a 10 ₽ order. Never open an
      // unverified checkout; wait for its amount from the server, not from the input.
      const wrongAmount = result.ok && object(result.data).amount !== principal
      if (url && !wrongAmount) window.location.assign(url)
      else {
        await load() // if the provider failed after creating an order, don't offer a second charge
        if (action === operation && allowed) alert(wrongAmount ? s.unverified : s.unknown)
      }
    } catch {
      if (call === epoch) {
        form.hidden = true
        recheck.hidden = false
        await load()
        if (action === operation && allowed) alert(s.unknown)
      }
    } finally {
      // load() / reset() might have established a newer session.
      if (action === operation && allowed) {
        busy = false
        enable(true)
      }
    }
  })
  recheck.addEventListener('click', () => {
    if (busy || !allowed) return
    const action = ++operation
    busy = true
    enable(true)
    void load().finally(() => {
      if (action === operation && allowed) {
        busy = false
        enable(true)
      }
    })
  })
  window.addEventListener('pageshow', (event) => {
    if (event.persisted && allowed && !busy) void load()
  })
  return { load, reset }
}
