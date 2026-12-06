import { describe, expect, it, vi } from 'vitest'
import type { ErrorSubject } from './service-error'

let language = 'ru'
vi.mock('./settings.svelte', () => ({ settings: { get: () => language } }))

const { serviceErrorText } = await import('./service-error')

const REMOVED = 'SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)'

/** Общая таблица с iPhone: те же строки и ожидания — в ios/SonarTests/ServiceErrorTextTests.swift (`table`). Менять в обоих местах. */
const table: Array<[string, string, ErrorSubject, string]> = [
  ['404 SoundCloud, трек', REMOVED, 'track', REMOVED],
  ['404 SoundCloud, список', REMOVED, 'list', 'SoundCloud: Не найдено: удалено или закрыто'],
  ['404 Яндекс, трек', 'Яндекс Музыка: не найдено (HTTP 404)', 'track', 'Яндекс Музыка: Не найдено: удалено или закрыто'],
  ['404 Яндекс, список', 'Яндекс Музыка: не найдено (HTTP 404)', 'list', 'Яндекс Музыка: Не найдено: удалено или закрыто'],
  ['401', 'YouTube Music: токен не подошёл или устарел (HTTP 401)', 'track', 'YouTube Music: токен не подошёл или устарел (HTTP 401)'],
  ['403', 'Яндекс Музыка: токен не подошёл или устарел (HTTP 403)', 'track', 'Яндекс Музыка: Нет доступа (HTTP 403)'],
  ['402', 'Яндекс Музыка: сервис ответил ошибкой (HTTP 402)', 'track', 'Яндекс Музыка: Нужна подписка сервиса (HTTP 402)'],
  ['429', 'SoundCloud: слишком много запросов, подожди минуту (HTTP 429)', 'track', 'SoundCloud: Сервис ограничил запросы (HTTP 429), попробуй позже'],
  ['451', 'Яндекс Музыка: недоступно в твоей стране (HTTP 451)', 'track', 'Яндекс Музыка: недоступно в твоей стране (HTTP 451)'],
  ['503', 'YouTube Music: сервис ответил ошибкой (HTTP 503)', 'track', 'YouTube Music: Сервис недоступен (HTTP 503)'],
  ['500', 'SoundCloud: сервис ответил ошибкой (HTTP 500)', 'list', 'SoundCloud: Сервис недоступен (HTTP 500)'],
  ['другой код', 'Яндекс Музыка: сервис ответил ошибкой (HTTP 418)', 'track', 'Яндекс Музыка: Ошибка: HTTP 418'],
  ['нет сети', 'SoundCloud: нет сети', 'track', 'SoundCloud: Нет сети'],
  ['таймаут', 'YouTube Music: сервис не ответил вовремя', 'track', 'YouTube Music: Сервис не ответил вовремя'],
]

describe('serviceErrorText', () => {
  it.each(table)('таблица с iPhone: %s', (_name, raw, subject, expected) => {
    expect(serviceErrorText(raw, subject)).toBe(expected)
  })
  it('вид по умолчанию — трек', () => {
    expect(serviceErrorText(REMOVED)).toBe(REMOVED)
  })
  it('без названия сервиса в тексте — и в ответе его нет', () => {
    expect(serviceErrorText('error sending request for url (https://x): dns error')).toBe('Нет сети')
    expect(serviceErrorText('Сервис не ответил за минуту — попробуй ещё раз')).toBe('Сервис не ответил вовремя')
    expect(serviceErrorText('operation timed out')).toBe('Сервис не ответил вовремя')
  })
  it('«не найден» без кода — из ответа сервиса, одна общая фраза', () => {
    expect(serviceErrorText('Spotify: плейлист не найден')).toBe('Spotify: Не найдено: удалено или закрыто')
    expect(serviceErrorText('Spotify: артист не найден')).toBe('Spotify: Не найдено: удалено или закрыто')
    expect(serviceErrorText('Аккаунт не найден')).toBe('Аккаунт не найден')
  })
  it('офлайн-режим и готовые фразы остаются как есть', () => {
    expect(serviceErrorText('Нет доступа к сети: включён офлайн-режим')).toBe('Нет доступа к сети: включён офлайн-режим')
    expect(serviceErrorText('Spotify: непонятный ответ веб-плеера')).toBe('Spotify: непонятный ответ веб-плеера')
  })
  it('«Ошибка:» — только сырому техническому тексту', () => {
    expect(serviceErrorText('os error 5: access denied')).toBe('Ошибка: os error 5: access denied')
    expect(serviceErrorText('request failed')).toBe('Ошибка: request failed')
    expect(serviceErrorText('')).toBe('Ошибка: ?')
  })
  it('без признаков сырой ошибки и с готовым префиксом — без «Ошибка:»', () => {
    expect(serviceErrorText('unexpected EOF')).toBe('unexpected EOF')
    expect(serviceErrorText('Account is blocked')).toBe('Account is blocked')
    expect(serviceErrorText('Error: Account is blocked')).toBe('Error: Account is blocked')
  })
  it('переводится на выбранный язык', () => {
    language = 'en'
    expect(serviceErrorText('Spotify: не найдено (HTTP 404)')).toBe('Spotify: Not found: removed or closed')
    expect(serviceErrorText('Spotify: токен не подошёл или устарел (HTTP 401)')).toBe('Spotify: the token is invalid or expired (HTTP 401)')
    expect(serviceErrorText('Spotify: слишком много запросов, подожди минуту (HTTP 429)')).toBe(
      'Spotify: The service is limiting requests (HTTP 429), try again later',
    )
    expect(serviceErrorText('Error: Account is blocked')).toBe('Error: Account is blocked')
    language = 'ru'
  })
})
