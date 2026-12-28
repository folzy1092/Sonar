import { describe, expect, it } from 'vitest'
import { parseUserCount, usersText } from './hero-users'

const ok = { users: 1234 }

describe('счётчик пользователей в герое', () => {
  it('число берётся из поля users ответа /status/users', () => {
    expect(parseUserCount(ok)).toBe(1234)
  })

  it('нет поля, ноль, не число или чужой ответ — таблетка скрыта', () => {
    expect(parseUserCount({ ...ok, users: 0 })).toBeNull()
    expect(parseUserCount({ ...ok, users: '5' })).toBeNull()
    expect(parseUserCount({ state: 'ok', checked_at: 1 })).toBeNull()
    expect(parseUserCount({ users: 10, avatars: [] })).toBeNull()
    expect(parseUserCount({ users: 1.5 })).toBeNull()
    expect(parseUserCount({ users: Infinity })).toBeNull()
    expect(parseUserCount({ users: -1 })).toBeNull()
    expect(parseUserCount(null)).toBeNull()
  })

  it('число с разделителями тысяч по языку, шаблон из словаря', () => {
    expect(usersText('Users: {n}', 1234567, 'en')).toBe('Users: 1,234,567')
    expect(usersText('Пользователей: {n}', 987, 'ru')).toBe('Пользователей: 987')
    expect(usersText('Nutzer: {n}', 1234, 'de')).toBe('Nutzer: 1.234')
  })
})
