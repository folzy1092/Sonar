import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { USERNAME_RE } from './plans'
import {
  REF_ALPHABET,
  REF_TTL_MS,
  accountLabel,
  avatarSrc,
  isRefCode,
  nickLetter,
  packRef,
  readRef,
  readWho,
  refFromSearch,
  refToStore,
  withRefStart,
} from './header-session'
import { WHO_ATTR } from './inline-scripts.mjs'

const NOW = Date.UTC(2026, 11, 7, 12)

describe('cookie sonar_who', () => {
  it('достаёт ник среди других cookie', () => {
    expect(readWho('a=1; sonar_who=mira; b=2')).toBe('mira')
    expect(readWho('sonar_who=mira')).toBe('mira')
  })

  it('нет cookie — null; похожее имя не считается', () => {
    expect(readWho('')).toBeNull()
    expect(readWho('x_sonar_who=mira; sonar_whom=mira')).toBeNull()
  })

  it('URL-кодирование разбирается; битое и не-ник отбрасываются', () => {
    expect(readWho('sonar_who=mi%72a')).toBe('mira')
    expect(readWho('sonar_who=%E0%A4%A')).toBeNull()
    expect(readWho('sonar_who=%3Cimg%20src%3Dx%3E')).toBeNull()
    expect(readWho('sonar_who=ab')).toBeNull()
    expect(readWho('sonar_who=' + 'a'.repeat(33))).toBeNull()
    expect(readWho('sonar_who=')).toBeNull()
  })

  it('формат ника тот же, что у регистрации', () => {
    for (const nick of ['abc', 'a_b.c9', 'a'.repeat(32)]) expect(USERNAME_RE.test(nick) && readWho(`sonar_who=${nick}`) === nick).toBe(true)
    for (const nick of ['ab', 'Abc', 'a b', 'a-b']) expect(readWho(`sonar_who=${encodeURIComponent(nick)}`)).toBeNull()
  })

  it('аватар — свой /api, буква — первая заглавная, подпись из шаблона', () => {
    expect(avatarSrc('mira')).toBe('/api/public/users/mira/avatar')
    expect(nickLetter('mira')).toBe('M')
    expect(nickLetter('_x')).toBe('_')
    expect(nickLetter('')).toBe('')
    expect(accountLabel('mira', 'Кабинет · @{nick}')).toBe('Кабинет · @mira')
  })

  it('встроенный скрипт шапки ставит data-who из той же cookie', () => {
    const root: { dataset: Record<string, string> } = { dataset: {} }
    new Function('document', WHO_ATTR)({ cookie: 'a=1; sonar_who=mira', documentElement: root })
    expect(root.dataset.who).toBe('1')
    const none: { dataset: Record<string, string> } = { dataset: {} }
    new Function('document', WHO_ATTR)({ cookie: 'a=1', documentElement: none })
    expect(none.dataset.who).toBeUndefined()
  })
})

describe('код приглашения', () => {
  it('алфавит — как на сервере', () => {
    const server = readFileSync(new URL('../../../server/sonar/accounts.py', import.meta.url), 'utf8')
    expect(server).toContain(`REF_ALPHABET = "${REF_ALPHABET}"`)
  })

  it('6 знаков из алфавита, остальное — нет', () => {
    expect(isRefCode('ABC234')).toBe(true)
    for (const bad of ['', 'ABC23', 'ABC2345', 'abc234', 'ABCO23', 'ABC1I2', 'ABC 23', null, 5]) expect(isRefCode(bad)).toBe(false)
  })

  it('берётся из ?ref=', () => {
    expect(refFromSearch('?ref=ABC234')).toBe('ABC234')
    expect(refFromSearch('?a=1&ref=ABC234&b=2')).toBe('ABC234')
    expect(refFromSearch('?ref=ABC234x')).toBeNull()
    expect(refFromSearch('?ref=')).toBeNull()
    expect(refFromSearch('')).toBeNull()
  })

  it('хранится 30 дней и затем умирает', () => {
    const raw = packRef('ABC234', NOW)
    expect(readRef(raw, NOW)).toBe('ABC234')
    expect(readRef(raw, NOW + REF_TTL_MS - 1)).toBe('ABC234')
    expect(readRef(raw, NOW + REF_TTL_MS)).toBeNull()
  })

  it('мусор в хранилище — нет кода', () => {
    for (const raw of [null, '', 'x', '{', 'null', '[]', '{"code":"ABC234"}', '{"code":"zzz","until":9e15}', '{"code":"ABC234","until":"9"}'])
      expect(readRef(raw, NOW)).toBeNull()
  })

  it('вошедший код не пишет; без верного ?ref= — тоже; новый код заменяет прежний', () => {
    expect(refToStore('mira', '?ref=ABC234', NOW)).toBeNull()
    expect(refToStore(null, '?ref=bad', NOW)).toBeNull()
    expect(refToStore(null, '', NOW)).toBeNull()
    expect(readRef(refToStore(null, '?ref=ABC234', NOW), NOW)).toBe('ABC234')
  })
})

describe('ссылка на бота', () => {
  it('дописывает start=ref_<код>', () => {
    expect(withRefStart('https://t.me/SonarMusicApp', 'ABC234')).toBe('https://t.me/SonarMusicApp?start=ref_ABC234')
    expect(withRefStart('https://t.me/SonarMusicApp/', 'ABC234')).toBe('https://t.me/SonarMusicApp/?start=ref_ABC234')
    expect(withRefStart('https://t.me/SonarMusicApp?x=1#h', 'ABC234')).toBe('https://t.me/SonarMusicApp?x=1&start=ref_ABC234#h')
  })

  it('свой start не трогает', () => {
    expect(withRefStart('https://t.me/SonarMusicApp?start=report', 'ABC234')).toBe('https://t.me/SonarMusicApp?start=report')
    expect(withRefStart('https://t.me/SonarMusicApp?start=ref_ZZZ222', 'ABC234')).toBe('https://t.me/SonarMusicApp?start=ref_ZZZ222')
  })

  it('чужие ссылки и плохой код — без изменений', () => {
    expect(withRefStart('https://t.me/SonarMusicApp2', 'ABC234')).toBe('https://t.me/SonarMusicApp2')
    expect(withRefStart('https://t.me/other', 'ABC234')).toBe('https://t.me/other')
    expect(withRefStart('https://t.me/SonarMusicApp', 'bad')).toBe('https://t.me/SonarMusicApp')
  })
})
