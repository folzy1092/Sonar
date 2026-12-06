import { describe, expect, it, vi } from 'vitest'

let language = 'ru'
vi.mock('./settings.svelte', () => ({ settings: { get: () => language } }))

const { serviceErrorText } = await import('./service-error')

describe('serviceErrorText', () => {
  it('404: не найдено с настоящим кодом', () => {
    expect(serviceErrorText('Spotify: не найдено (HTTP 404)')).toBe('Spotify: Не найдено (HTTP 404): трек или плейлист удалён или закрыт')
  })
  it('404 SoundCloud: удалено по жалобе правообладателя', () => {
    expect(serviceErrorText('SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)')).toBe(
      'SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)',
    )
  })
  it('402, 403, 429', () => {
    expect(serviceErrorText('Яндекс Музыка: сервис ответил ошибкой (HTTP 402)')).toBe('Яндекс Музыка: Нужна подписка сервиса (HTTP 402)')
    expect(serviceErrorText('Spotify: токен не подошёл или устарел (HTTP 403)')).toBe('Spotify: Нет доступа (HTTP 403)')
    expect(serviceErrorText('Spotify: слишком много запросов, подожди минуту (HTTP 429)')).toBe(
      'Spotify: Сервис ограничил запросы (HTTP 429), попробуй позже',
    )
  })
  it('5xx — с настоящим кодом', () => {
    expect(serviceErrorText('Spotify: сервис ответил ошибкой (HTTP 503)')).toBe('Spotify: Сервис недоступен (HTTP 503)')
    expect(serviceErrorText('SoundCloud: сервис ответил ошибкой (HTTP 502)')).toBe('SoundCloud: Сервис недоступен (HTTP 502)')
  })
  it('401 и 451 — прежняя причина Rust, код на месте', () => {
    expect(serviceErrorText('Spotify: токен не подошёл или устарел (HTTP 401)')).toBe('Spotify: токен не подошёл или устарел (HTTP 401)')
    expect(serviceErrorText('Spotify: недоступно в твоей стране (HTTP 451)')).toBe('Spotify: недоступно в твоей стране (HTTP 451)')
  })
  it('другой код — «Ошибка: HTTP …»', () => {
    expect(serviceErrorText('Spotify: сервис ответил ошибкой (HTTP 418)')).toBe('Spotify: Ошибка: HTTP 418')
  })
  it('нет сети', () => {
    expect(serviceErrorText('Spotify: нет сети')).toBe('Spotify: Нет сети')
    expect(serviceErrorText('error sending request for url (https://x): dns error')).toBe('Нет сети')
  })
  it('таймаут', () => {
    expect(serviceErrorText('Spotify: сервис не ответил вовремя')).toBe('Spotify: Сервис не ответил вовремя')
    expect(serviceErrorText('Сервис не ответил за минуту — попробуй ещё раз')).toBe('Сервис не ответил вовремя')
    expect(serviceErrorText('operation timed out')).toBe('Сервис не ответил вовремя')
  })
  it('«не найден» без кода (Spotify отвечает 200) — только из ответа сервиса', () => {
    expect(serviceErrorText('Spotify: плейлист не найден')).toBe('Spotify: Не найдено: трек или плейлист удалён или закрыт')
    expect(serviceErrorText('Аккаунт не найден')).toBe('Аккаунт не найден')
  })
  it('офлайн-режим и готовые фразы остаются как есть', () => {
    expect(serviceErrorText('Нет доступа к сети: включён офлайн-режим')).toBe('Нет доступа к сети: включён офлайн-режим')
    expect(serviceErrorText('Spotify: непонятный ответ веб-плеера')).toBe('Spotify: непонятный ответ веб-плеера')
  })
  it('сырое техническое — «Ошибка: …»', () => {
    expect(serviceErrorText('unexpected EOF')).toBe('Ошибка: unexpected EOF')
  })
  it('переводится на выбранный язык', () => {
    language = 'en'
    expect(serviceErrorText('Spotify: не найдено (HTTP 404)')).toBe('Spotify: Not found (HTTP 404): the track or playlist was removed or is private')
    expect(serviceErrorText('Spotify: слишком много запросов, подожди минуту (HTTP 429)')).toBe(
      'Spotify: The service is limiting requests (HTTP 429), try again later',
    )
    language = 'ru'
  })
})
