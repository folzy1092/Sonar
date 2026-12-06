import { describe, expect, it } from 'vitest'
import { lastResult, parseWebhook, parseWebhooks, shortUrl } from './webhooks'
import fixture from './webhooks.fixture.json'

const hook = {
  id: 'a1b2c3d4e5f60718',
  url: 'https://ha.example/api/webhook/sonar',
  events: ['track.started', 'nope'],
  enabled: true,
  fails: 0,
  last_status: 200,
  last_error: null,
  last_at: 1,
  created_at: 1,
  discord: false,
}

describe('parseWebhook', () => {
  it('keeps known events only', () => {
    expect(parseWebhook(hook)?.events).toEqual(['track.started'])
  })

  it('rejects bad id or non-https url', () => {
    expect(parseWebhook({ ...hook, id: 'x' })).toBeNull()
    expect(parseWebhook({ ...hook, url: 'http://ha.example' })).toBeNull()
    expect(parseWebhook(null)).toBeNull()
  })

  it('list is capped at max', () => {
    const many = Array.from({ length: 5 }, (_, i) => ({ ...hook, id: `a1b2c3d4e5f6071${i}` }))
    expect(parseWebhooks({ items: many, max: 3 }).items).toHaveLength(3)
    expect(parseWebhooks('junk')).toEqual({ items: [], max: 3 })
  })
})

describe('lastResult', () => {
  const at = { last_at: 5 }
  it('reads status classes', () => {
    expect(lastResult({ last_status: null, last_error: null, last_at: null })).toEqual({ kind: 'never' })
    expect(lastResult({ ...at, last_status: 204, last_error: null })).toEqual({ kind: 'ok', status: 204 })
    expect(lastResult({ ...at, last_status: 302, last_error: 'x' })).toEqual({ kind: 'redirect', status: 302 })
    expect(lastResult({ ...at, last_status: 500, last_error: 'Ответ 500' })).toEqual({ kind: 'http', status: 500 })
  })

  it('reads network failures', () => {
    expect(lastResult({ ...at, last_status: 0, last_error: 'Не ответил за 5 с' })).toEqual({ kind: 'timeout' })
    expect(lastResult({ ...at, last_status: 0, last_error: 'Адрес ведёт во внутреннюю сеть' })).toEqual({ kind: 'blocked' })
    expect(lastResult({ ...at, last_status: 0, last_error: 'Не соединился: ClientConnectorError' }).kind).toBe('network')
  })
})

describe('shortUrl', () => {
  it('hides the secret tail of the path', () => {
    expect(shortUrl('https://discord.com/api/webhooks/123/SECRET')).toBe('discord.com/api/…')
    expect(shortUrl('https://hook.example')).toBe('hook.example')
  })

  it('shows the server mask as is, without scheme', () => {
    expect(shortUrl('https://discord.com/.../mnop')).toBe('discord.com/.../mnop')
    expect(shortUrl('https://hooks.example/...')).toBe('hooks.example/...')
    expect(shortUrl('https://ha.example:8123/.../efgh')).toBe('ha.example:8123/.../efgh')
  })
})

// Общий пример с iPhone (`ios/SonarTests/WebhooksTests.swift`): правила разбора и подписи — одни.
describe('общий пример с iPhone', () => {
  it('разбор', () => {
    for (const c of fixture.parse) {
      const got = parseWebhook(c.raw)
      const want = c.expect
      expect(got && { id: got.id, events: got.events, enabled: got.enabled, fails: got.fails, discord: got.discord }, c.name).toEqual(want)
    }
  })

  it('последняя доставка', () => {
    for (const c of fixture.last) {
      expect(lastResult({ last_status: c.status, last_error: c.error, last_at: c.at }).kind, JSON.stringify(c)).toBe(c.expect)
    }
  })

  it('короткий адрес', () => {
    for (const c of fixture.short) expect(shortUrl(c.url)).toBe(c.expect)
  })
})
