import { describe, expect, it } from 'vitest'
import { usersFromStatus, usersText } from './hero-users'

const ok = { state: 'ok', checked_at: 1_800_000_000, users: 1234 }

describe('счётчик пользователей в герое', () => {
  it('число берётся из поля users ответа /status', () => {
    expect(usersFromStatus(ok)).toBe(1234)
  })

  it('нет поля, ноль, не число или чужой ответ — таблетка скрыта', () => {
    expect(usersFromStatus({ ...ok, users: 0 })).toBeNull()
    expect(usersFromStatus({ ...ok, users: '5' })).toBeNull()
    expect(usersFromStatus({ state: 'ok', checked_at: 1 })).toBeNull()
    expect(usersFromStatus({ users: 10 })).toBeNull()
    expect(usersFromStatus(null)).toBeNull()
  })

  it('число с разделителями тысяч по языку, шаблон из словаря', () => {
    expect(usersText('Users: {n}', 1234567, 'en')).toBe('Users: 1,234,567')
    expect(usersText('Пользователей: {n}', 987, 'ru')).toBe('Пользователей: 987')
    expect(usersText('Nutzer: {n}', 1234, 'de')).toBe('Nutzer: 1.234')
  })
})
