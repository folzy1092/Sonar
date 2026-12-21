type RequestTopup = (path: string, init?: { method?: string }) => Promise<{
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}>

const PATH = '/profile/test-topup'
const copy: Record<string, string> = {
  created: 'Создаем платеж в Platega.',
  pending: 'Ждем подтверждения от Platega.',
  paid: 'Platega подтвердила пополнение.',
  canceled: 'Платеж отменен.',
  refunded: 'Платеж возвращен.',
  chargeback: 'Пополнение отменено после возврата.',
  disputed: 'Платеж на проверке, эти 10 ₽ временно недоступны.',
  partial_review: 'Частичный возврат на сверке, эти 10 ₽ пока недоступны.',
  failed: 'Ссылка не получена. Сначала проверь платеж в кабинете Platega.',
  test_reviewed: 'Предыдущий заказ сверили и закрыли без зачисления. Можно начать новый тест.',
  mismatch: 'Зачисления нет. Сверь существующий заказ без повторной оплаты.',
}

function object(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? value as Record<string, unknown> : {}
}

export function readOwnerTopup(value: unknown) {
  const x = object(value)
  if (x.enabled !== true || !Number.isSafeInteger(x.balance)
    || !(x.order_id === null || typeof x.order_id === 'string')
    || !(x.status === null || typeof x.status === 'string')) return null
  const note = typeof x.check_note === 'string' && ['pending', 'mismatch'].includes(String(x.status)) ? x.check_note : ''
  const receipt = x.status === 'paid' && typeof x.receipt === 'string' ? x.receipt : ''
  return { ...(receipt ? { receipt } : {}), ...(note ? { note } : {}), balance: x.balance as number, order: x.order_id, status: x.status, canStart: x.can_start === true || (x.can_start === undefined && x.order_id === null) }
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
  const terms = card?.querySelector<HTMLElement>('#owner-topup-amount')
  const balance = card?.querySelector<HTMLElement>('[data-topup-balance]')
  const status = card?.querySelector<HTMLElement>('[data-topup-status]')
  const error = card?.querySelector<HTMLElement>('[data-topup-error]')
  const start = card?.querySelector<HTMLButtonElement>('[data-topup-start]')
  const recheck = card?.querySelector<HTMLButtonElement>('[data-topup-recheck]')
  if (!card || !balance || !status || !error || !start || !recheck) return { async load() {}, reset() {} }
  let epoch = 0
  let operation = 0
  let busy = false
  let allowed = false
  const enable = (value: boolean) => {
    allowed = value
    card.hidden = !value
    start.disabled = !value || busy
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
    balance.textContent = status.textContent = ''
    alert('')
  }
  const load = async (manual = false) => {
    const call = ++epoch
    try {
      const result = await request(manual ? PATH + '?recheck=1' : PATH)
      if (call !== epoch) return
      const value = result.ok ? readOwnerTopup(result.data) : null
      if (!value) {
        reset()
        return
      }
      const message = value.status && Object.hasOwn(copy, value.status) ? copy[value.status] : ''
      status.textContent = value.note ? value.note + '. Не оплачивай повторно.'
        : value.receipt || message || 'Один платеж. Подписку и бонусы не начисляем.'
      if (terms) terms.hidden = !value.canStart
      balance.textContent = `${value.balance.toLocaleString('ru-RU')} ₽`
      start.hidden = !value.canStart
      recheck.hidden = value.order === null || value.canStart || !['pending', 'mismatch'].includes(value.status ?? '')
      enable(true)
      alert('')
    } catch {
      if (call === epoch && allowed) alert('Не получилось проверить баланс. Попробуй еще раз.')
    }
  }
  start.addEventListener('click', async () => {
    if (!allowed || busy || start.hidden) return
    const call = epoch
    const action = ++operation
    busy = true
    enable(true)
    alert('')
    try {
      const result = await request(PATH, { method: 'POST' })
      if (call !== epoch) return
      if (result.status === 401 || result.status === 404) {
        reset()
        return
      }
      if (result.status === 409) {
        await load() // another tab could already be waiting for payment
        return
      }
      const url = result.ok ? checkoutUrl(result.data) : null
      if (url) window.location.assign(url)
      else {
        await load() // if the provider failed after creating an order, don't offer a second charge
        if (action === operation && allowed) alert('Не получилось открыть оплату. Сначала проверь заказ, не повторяй платеж.')
      }
    } catch {
      if (call === epoch) {
        await load()
        if (action === operation && allowed) alert('Связь прервалась. Проверь заказ перед повтором.')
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
    void load(true).finally(() => {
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
