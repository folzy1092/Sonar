import { describe, expect, it } from 'vitest'
import {
  amountLabel,
  mergePurchases,
  purchaseDate,
  purchaseTitle,
  purchasesQuery,
  readMethod,
  readNote,
  readPurchasePage,
  termLabel,
  type Purchase,
  type TermLabels,
} from './account-purchases'
import { findPlan } from './plans'

const AT = Date.UTC(2026, 11, 7, 12)
const labels: TermLabels = { known: { '1': '1 месяц', '3': '3 месяца', '6': '6 месяцев', '12': '12 месяцев' }, other: '{n} мес.' }

const order = (over: Record<string, unknown> = {}) => ({
  id: 'o1',
  kind: 'order',
  plan: 'pod',
  months: 1,
  amount: 425,
  currency: 'RUB',
  method: 'sbp',
  status: 'paid',
  created_at: AT,
  paid_at: AT,
  ...over,
})

const purchase = (over: Partial<Purchase> = {}): Purchase => ({
  id: 'o1',
  kind: 'order',
  plan: findPlan('echo'),
  months: 1,
  amount: 285,
  currency: 'RUB',
  method: 'sbp',
  note: null,
  createdAt: AT,
  ...over,
})

describe('подпись тарифа и срока', () => {
  it('«Deep Echo · 1 месяц»', () => {
    expect(purchaseTitle(purchase(), labels)).toBe('Deep Echo · 1 месяц')
    expect(purchaseTitle(purchase({ months: 12 }), labels)).toBe('Deep Echo · 12 месяцев')
  })

  it('срок не из списка — «{n} мес.»', () => {
    expect(termLabel(2, labels)).toBe('2 мес.')
    expect(purchaseTitle(purchase({ months: 24 }), labels)).toBe('Deep Echo · 24 мес.')
  })

  it('неизвестный тариф или срок пропускаются, совсем пусто — «Sonar Deep»', () => {
    expect(purchaseTitle(purchase({ plan: null }), labels)).toBe('1 месяц')
    expect(purchaseTitle(purchase({ months: 0 }), labels)).toBe('Deep Echo')
    expect(purchaseTitle(purchase({ plan: null, months: 0 }), labels)).toBe('Sonar Deep')
  })
})

describe('способ оплаты', () => {
  it('знакомые способы остаются как есть', () => {
    for (const m of ['sbp', 'card', 'erip', 'intl_card', 'crypto', 'sberpay', 'balance']) expect(readMethod(m)).toBe(m)
  })

  it('пусто, незнакомое и не строка — other', () => {
    expect(readMethod(null)).toBe('other')
    expect(readMethod('other')).toBe('other')
    expect(readMethod('bitcoin')).toBe('other')
    expect(readMethod(11)).toBe('other')
  })
})

describe('статус', () => {
  it('оплаченная покупка пометки не имеет', () => {
    expect(readNote('paid')).toBeNull()
  })

  it('ждёт оплаты, возврат, оспорено (disputed и chargeback — одно и то же)', () => {
    expect(readNote('pending')).toBe('pending')
    expect(readNote('refunded')).toBe('refunded')
    expect(readNote('chargeback')).toBe('disputed')
    expect(readNote('disputed')).toBe('disputed')
  })

  it('незнакомый статус — без пометки', () => {
    expect(readNote('weird')).toBeNull()
    expect(readNote(undefined)).toBeNull()
  })
})

describe('сумма и дата', () => {
  it('рубли с пробелом тысяч', () => {
    expect(amountLabel({ amount: 425, currency: 'RUB' })).toBe('425 ₽')
    expect(amountLabel({ amount: 1799, currency: 'RUB' })).toBe('1 799 ₽')
    expect(amountLabel({ amount: 0, currency: 'RUB' })).toBe('0 ₽')
  })

  it('копейки только если они есть; другая валюта — кодом', () => {
    expect(amountLabel({ amount: 425.5, currency: 'RUB' })).toBe('425.50 ₽')
    expect(amountLabel({ amount: 12, currency: 'USD' })).toBe('12 USD')
  })

  it('дата — по языку страницы', () => {
    expect(purchaseDate({ createdAt: AT }, 'ru', 'UTC')).toBe('7 декабря 2026 г.')
    expect(purchaseDate({ createdAt: AT }, 'en', 'UTC')).toBe('December 7, 2026')
  })
})

describe('разбор ответа /api/web/purchases', () => {
  it('читает заказ и покупку с баланса', () => {
    const page = readPurchasePage({
      items: [order(), order({ id: 'b_7', kind: 'balance', method: 'balance', plan: 'ping', amount: 150 })],
      next_before: '1700000000000:o0',
    })
    expect(page?.nextBefore).toBe('1700000000000:o0')
    expect(page?.items).toHaveLength(2)
    expect(page?.items[0]).toMatchObject({ id: 'o1', kind: 'order', method: 'sbp', note: null, amount: 425, createdAt: AT })
    expect(page?.items[0].plan?.name).toBe('Pod')
    expect(page?.items[1]).toMatchObject({ id: 'b_7', kind: 'balance', method: 'balance', note: null })
  })

  it('method null у заказа — other; незнакомый тариф — без тарифа', () => {
    const page = readPurchasePage({ items: [order({ method: null, plan: 'gold' })], next_before: null })
    expect(page?.items[0].method).toBe('other')
    expect(page?.items[0].plan).toBeNull()
  })

  it('последняя страница: next_before null, пустая строка и не строка — конец', () => {
    expect(readPurchasePage({ items: [], next_before: null })?.nextBefore).toBeNull()
    expect(readPurchasePage({ items: [], next_before: '' })?.nextBefore).toBeNull()
    expect(readPurchasePage({ items: [] })?.nextBefore).toBeNull()
    expect(readPurchasePage({ items: [], next_before: 5 })?.nextBefore).toBeNull()
  })

  it('мусор вместо тела — null', () => {
    expect(readPurchasePage(null)).toBeNull()
    expect(readPurchasePage('x')).toBeNull()
    expect(readPurchasePage([])).toBeNull()
    expect(readPurchasePage({ items: 'x' })).toBeNull()
    expect(readPurchasePage({})).toBeNull()
  })

  it('строки с мусором пропускаются, остальные остаются', () => {
    const page = readPurchasePage({
      items: [
        null,
        'x',
        order({ id: '' }),
        order({ id: 5 }),
        order({ kind: 'gift' }),
        order({ amount: 'много' }),
        order({ amount: -1 }),
        order({ amount: Number.NaN }),
        order({ created_at: 'вчера' }),
        order({ created_at: 0 }),
        order({ id: 'ok', months: 'три', currency: 7 }),
      ],
      next_before: null,
    })
    expect(page?.items.map((p) => p.id)).toEqual(['ok'])
    expect(page?.items[0]).toMatchObject({ months: 0, currency: 'RUB' })
  })

  it('пометки: ждёт оплаты, возврат, оспорено; у покупки с баланса — никогда', () => {
    const page = readPurchasePage({
      items: [
        order({ id: 'a', status: 'pending' }),
        order({ id: 'b', status: 'refunded' }),
        order({ id: 'c', status: 'chargeback' }),
        order({ id: 'd', status: 'paid' }),
        order({ id: 'b_1', kind: 'balance', status: 'pending' }),
      ],
      next_before: null,
    })
    expect(page?.items.map((p) => p.note)).toEqual(['pending', 'refunded', 'disputed', null, null])
  })
})

describe('страницы', () => {
  it('первая страница — без before, следующая — с курсором как есть', () => {
    expect(purchasesQuery(null)).toBe('?limit=20')
    expect(purchasesQuery('1700000000000:b_7')).toBe('?limit=20&before=1700000000000%3Ab_7')
    expect(new URLSearchParams(purchasesQuery('1700000000000:b_7')).get('before')).toBe('1700000000000:b_7')
  })

  it('повтор по id при добавлении страницы выбрасывается', () => {
    const merged = mergePurchases([purchase({ id: 'a' }), purchase({ id: 'b' })], [purchase({ id: 'b' }), purchase({ id: 'c' })])
    expect(merged.map((p) => p.id)).toEqual(['a', 'b', 'c'])
  })
})
