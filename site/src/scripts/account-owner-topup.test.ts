import { describe, expect, it, vi } from 'vitest'
import { checkoutUrl, initOwnerTopup, readOwnerTopup } from './account-owner-topup'
import profilePanel from '../components/account/ProfilePanel.astro?raw'
describe('owner test topup profile', () => {
  it('only shows an explicitly enabled, correctly shaped result', () => {
    expect(readOwnerTopup({ enabled: true, balance: 10, order_id: 'p_id', status: 'paid' }))
      .toEqual({ balance: 10, order: 'p_id', status: 'paid', canStart: false })
    expect(readOwnerTopup({ enabled: false, balance: 10, order_id: null, status: null })).toBe(null)
    expect(readOwnerTopup({ enabled: true, balance: '10', order_id: null, status: null })).toBe(null)
  })
  it('shows the confirmed receipt only for a credited order', () => {
    const receipt = 'Счёт 10 ₽. По сверке кассы 10,10 ₽. Зачислено 10 ₽.'
    const order = { enabled: true, balance: 14, order_id: 'p', status: 'paid', receipt }
    expect(readOwnerTopup(order)?.receipt).toBe(receipt)
    expect(readOwnerTopup({ ...order, status: 'mismatch' })?.receipt).toBeUndefined()
  })
  it('accepts only HTTPS checkout URLs without credentials', () => {
    expect(checkoutUrl({ url: 'https://pay.platega.io/id' })).toBe('https://pay.platega.io/id')
    for (const url of ['/account', 'javascript:alert(1)', 'http://pay.platega.io/id', 'https://host@pay.platega.io/id']) {
      expect(checkoutUrl({ url })).toBe(null)
    }
  })
})

it('keeps the previous reviewed order visible while enabling a distinct attempt', () => {
  expect(readOwnerTopup({ enabled: true, balance: 0, order_id: 'p_old', status: 'test_reviewed', can_start: true }))
    .toEqual({ balance: 0, order: 'p_old', status: 'test_reviewed', canStart: true })
  expect(readOwnerTopup({ enabled: true, balance: 0, order_id: 'p_old', status: 'mismatch', can_start: false })?.canStart)
    .toBe(false)
})

it('shows Сделать тестовый платеж only after the previous mismatch is reviewed', async () => {
  expect(profilePanel).toMatch(/data-topup-start[^>]*>Сделать тестовый платеж</)
  expect(profilePanel).toContain('Счёт на 10 ₽ через СБП.')
  expect(profilePanel).toContain('Сверить существующий заказ')
  const handlers = new Map<string, () => void>()
  const controls = Object.fromEntries(['owner-topup', 'topup-balance', 'topup-status', 'topup-error',
    'topup-start', 'topup-recheck'].map(key => [`[data-${key}]`, {
    hidden: true, disabled: true, textContent: '', addEventListener(_event: string, fn: () => void) { handlers.set(key, fn) },
  }]))
  const node = { querySelector: (key: string) => key === '[data-owner-topup]' ? node : controls[key] }
  let data = { enabled: true, balance: 0, order_id: 'p_old', status: 'mismatch', can_start: false }
  const requests: Array<[string, string]> = []
  const request = async (path: string, init?: {method?: string}) => {
    requests.push([path, init?.method ?? 'GET'])
    return {
      ok: true, status: 200, data: { ...data, check_note: 'Касса не вернула сумму счёта' },
    }
  }
  vi.stubGlobal('window', { addEventListener() {} })
  let widget: ReturnType<typeof initOwnerTopup>
  try {
    widget = initOwnerTopup(node as unknown as HTMLElement, request)
  } finally {
    vi.unstubAllGlobals()
  }
  await widget.load()
  expect(requests).toEqual([['/profile/test-topup', 'GET']])
  expect(controls['[data-topup-start]'].hidden).toBe(true)
  expect(controls['[data-topup-recheck]'].hidden).toBe(false)
  expect(controls['[data-topup-status]'].textContent).toContain('не вернула сумму')
  handlers.get('topup-recheck')!()
  await vi.waitFor(() => expect(controls['[data-topup-recheck]'].disabled).toBe(false))
  expect(requests).toEqual([['/profile/test-topup', 'GET'], ['/profile/test-topup?recheck=1', 'GET']])
  data = { ...data, status: 'test_reviewed', can_start: true }
  await widget.load()
  expect(controls['[data-topup-start]'].hidden).toBe(false)
  expect(controls['[data-topup-recheck]'].hidden).toBe(true)
  expect(controls['[data-topup-status]'].textContent).toContain('закрыли без зачисления')
})
