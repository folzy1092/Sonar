import { describe, expect, it } from 'vitest'
import { afterMe, decideLinkEntry, readBotLogin, readLoginToken, readMeUsername } from './account-bot-login'

const TOKEN = 'abcDEF123_-abcDEF123_-xyz'
const BASE = 'https://try-sonar.ru/account'

describe('readLoginToken', () => {
  it('без параметра t — кода нет, адрес как был', () => {
    const href = `${BASE}#support`
    expect(readLoginToken(href)).toEqual({ token: null, cleanUrl: href })
  })

  it('верный t — код достаётся, адрес без параметра', () => {
    expect(readLoginToken(`${BASE}?t=${TOKEN}`)).toEqual({ token: TOKEN, cleanUrl: BASE })
  })

  it('t с хэшем — хэш остаётся', () => {
    expect(readLoginToken(`${BASE}?t=${TOKEN}#support`)).toEqual({ token: TOKEN, cleanUrl: `${BASE}#support` })
  })

  it('t среди других параметров — остальные остаются', () => {
    const { token, cleanUrl } = readLoginToken(`${BASE}?a=1&t=${TOKEN}&b=2#security`)
    expect(token).toBe(TOKEN)
    expect(cleanUrl).toBe(`${BASE}?a=1&b=2#security`)
  })

  it('граничные длины 20 и 64 принимаются', () => {
    expect(readLoginToken(`${BASE}?t=${'a'.repeat(20)}`).token).toBe('a'.repeat(20))
    expect(readLoginToken(`${BASE}?t=${'a'.repeat(64)}`).token).toBe('a'.repeat(64))
  })

  it.each([
    ['короткий', 'abc123'],
    ['19 знаков', 'a'.repeat(19)],
    ['65 знаков', 'a'.repeat(65)],
    ['с «/»', `${'a'.repeat(20)}%2Fabc`],
    ['с пробелом', `${'a'.repeat(20)}%20abc`],
    ['с плюсом (пробел)', `${'a'.repeat(20)}+abc`],
    ['200 знаков', 'a'.repeat(200)],
  ])('кривой t (%s) — кода нет, но из адреса t убран', (_name, value) => {
    expect(readLoginToken(`${BASE}?t=${value}&x=1#tab`)).toEqual({ token: null, cleanUrl: `${BASE}?x=1#tab` })
  })

  it('пустой t — кода нет, t из адреса убран', () => {
    expect(readLoginToken(`${BASE}?t=`)).toEqual({ token: null, cleanUrl: BASE })
  })

  it('не адрес — кода нет, строка как была', () => {
    expect(readLoginToken('/account?t=x')).toEqual({ token: null, cleanUrl: '/account?t=x' })
  })
})

describe('readBotLogin', () => {
  const err = (code: string) => ({ error: { code, message: '' } })

  it('200 — вошли, имя из ответа', () => {
    expect(readBotLogin(200, { user: {}, username: 'folzy' })).toEqual({ kind: 'ok', username: 'folzy' })
  })

  it('200 без имени — вошли, имя пустое', () => {
    expect(readBotLogin(200, { user: {} })).toEqual({ kind: 'ok', username: '' })
    expect(readBotLogin(200, null)).toEqual({ kind: 'ok', username: '' })
  })

  it('400 code_invalid — ссылка устарела', () => {
    expect(readBotLogin(400, err('code_invalid'))).toEqual({ kind: 'expired' })
  })

  it('403 account_banned — бан', () => {
    expect(readBotLogin(403, err('account_banned'))).toEqual({ kind: 'banned' })
  })

  it('чужой Origin, 5xx, 429 и пустой ответ — обычный путь через /me', () => {
    expect(readBotLogin(403, err('bad_origin'))).toEqual({ kind: 'fallback' })
    expect(readBotLogin(502, null)).toEqual({ kind: 'fallback' })
    expect(readBotLogin(429, err('too_many'))).toEqual({ kind: 'fallback' })
    expect(readBotLogin(500, err('internal'))).toEqual({ kind: 'fallback' })
    expect(readBotLogin(400, null)).toEqual({ kind: 'fallback' })
  })
})

describe('afterMe', () => {
  it('ссылка устарела, cookie живая — сразу в кабинет', () => {
    expect(afterMe(true, 'ok')).toBe('app')
  })

  it('ссылка устарела и сессии нет — вход с заметкой «ссылка устарела»', () => {
    expect(afterMe(true, 'unauthorized')).toBe('login-expired')
  })

  it('кода не было, cookie живая — кабинет', () => {
    expect(afterMe(false, 'ok')).toBe('app')
  })

  it('кода не было и сессии нет — обычный вход', () => {
    expect(afterMe(false, 'unauthorized')).toBe('login')
  })

  it('бан — бан, устарела ссылка или нет', () => {
    expect(afterMe(false, 'banned')).toBe('banned')
    expect(afterMe(true, 'banned')).toBe('banned')
  })
})

describe('readMeUsername', () => {
  it('ник берётся из user.username', () => {
    expect(readMeUsername({ user: { username: 'folzy', login: 'folzy' }, device_id: 'd1' })).toBe('folzy')
  })

  it('нет пользователя, пустой ник или не тот формат — null', () => {
    expect(readMeUsername(null)).toBeNull()
    expect(readMeUsername({})).toBeNull()
    expect(readMeUsername({ user: { username: '' } })).toBeNull()
    expect(readMeUsername({ user: 'folzy' })).toBeNull()
  })
})

describe('decideLinkEntry', () => {
  it('в адресе нет кода — обычный старт, живая сессия или нет', () => {
    expect(decideLinkEntry(null, null)).toEqual({ kind: 'normal' })
    expect(decideLinkEntry(null, 'folzy')).toEqual({ kind: 'normal' })
  })

  it('код есть, живой сессии нет — входим по коду сразу', () => {
    expect(decideLinkEntry(TOKEN, null)).toEqual({ kind: 'login', token: TOKEN })
  })

  it('код есть и уже вошёл — спрашиваем, код держим для «Войти по ссылке»', () => {
    expect(decideLinkEntry(TOKEN, 'folzy')).toEqual({ kind: 'confirm', token: TOKEN, username: 'folzy' })
  })
})
