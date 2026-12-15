import { describe, expect, it } from 'vitest'
import { avatarsFromStatus, usersFromStatus, usersText } from './hero-users'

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

describe('аватарки в герое', () => {
  it('берёт до пяти https-адресов, остальное отбрасывает', () => {
    const u = (n: number) => `https://try-sonar.ru/api/public/users/u${n}/avatar?v=x`
    expect(avatarsFromStatus({ avatars: [1, 2, 3, 4, 5, 6].map(u) })).toHaveLength(5)
    expect(avatarsFromStatus({ avatars: [u(1), 'javascript:1', 7, 'http://a/b'] })).toEqual([u(1)])
  })

  it('нет поля или не список — пусто', () => {
    expect(avatarsFromStatus(null)).toEqual([])
    expect(avatarsFromStatus({ avatars: 'x' })).toEqual([])
  })
})
