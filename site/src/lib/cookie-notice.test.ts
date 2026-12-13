import { describe, expect, it } from 'vitest'
import { COOKIE_ACK_KEY, acknowledgeCookies, isCookieAcknowledged } from './cookie-notice'

function memory(initial: Record<string, string> = {}) {
  const data = new Map(Object.entries(initial))
  return {
    getItem: (k: string) => data.get(k) ?? null,
    setItem: (k: string, v: string) => void data.set(k, v),
    data,
  }
}

const broken = {
  getItem: () => {
    throw new Error('SecurityError')
  },
  setItem: () => {
    throw new Error('QuotaExceededError')
  },
}

describe('плашка про cookie', () => {
  it('ключ тот, что описан в документах', () => {
    expect(COOKIE_ACK_KEY).toBe('sonar-cookie-ok')
  })

  it('пока не нажимали «Понятно» — не принято', () => {
    expect(isCookieAcknowledged(memory())).toBe(false)
    expect(isCookieAcknowledged(memory({ [COOKIE_ACK_KEY]: '0' }))).toBe(false)
  })

  it('после «Понятно» запись видна и при следующей загрузке', () => {
    const storage = memory()
    expect(acknowledgeCookies(storage)).toBe(true)
    expect(storage.data.get(COOKIE_ACK_KEY)).toBe('1')
    expect(isCookieAcknowledged(storage)).toBe(true)
  })

  it('хранилище закрыто (приватный режим) — без ошибок, плашка просто покажется снова', () => {
    expect(isCookieAcknowledged(null)).toBe(false)
    expect(isCookieAcknowledged(broken)).toBe(false)
    expect(acknowledgeCookies(null)).toBe(false)
    expect(acknowledgeCookies(broken)).toBe(false)
  })
})
