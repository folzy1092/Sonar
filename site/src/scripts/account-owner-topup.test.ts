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
  expect(profilePanel).toContain('Реальный платеж: 10 ₽ через СБП.')
  const controls = Object.fromEntries(['owner-topup', 'topup-balance', 'topup-status', 'topup-error',
    'topup-start', 'topup-recheck'].map(key => [`[data-${key}]`, {
    hidden: true, disabled: true, textContent: '', addEventListener() {},
  }]))
  const node = { querySelector: (key: string) => key === '[data-owner-topup]' ? node : controls[key] }
  let data = { enabled: true, balance: 0, order_id: 'p_old', status: 'mismatch', can_start: false }
  vi.stubGlobal('window', { addEventListener() {} })
  let widget: ReturnType<typeof initOwnerTopup>
  try {
    widget = initOwnerTopup(node as unknown as HTMLElement, async () => ({ ok: true, status: 200, data }))
  } finally {
    vi.unstubAllGlobals()
  }
  await widget.load()
  expect(controls['[data-topup-start]'].hidden).toBe(true)
  expect(controls['[data-topup-recheck]'].hidden).toBe(false)
  data = { ...data, status: 'test_reviewed', can_start: true }
  await widget.load()
  expect(controls['[data-topup-start]'].hidden).toBe(false)
  expect(controls['[data-topup-recheck]'].hidden).toBe(true)
  expect(controls['[data-topup-status]'].textContent).toContain('закрыли без зачисления')
})
