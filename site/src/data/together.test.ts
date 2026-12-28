import { describe, expect, it } from 'vitest'
import { CHECKED, COMPARE_COLUMNS, COMPARE_ROWS, PROVIDERS, STATES } from './together'

describe('WEB-04. Сравнение приложений', () => {
  it('сохраняет названия и дату без повторов', () => {
    expect(CHECKED).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    expect(COMPARE_ROWS.length).toBeGreaterThanOrEqual(10)
    expect(new Set(COMPARE_ROWS.map(r => r.text)).size).toBe(COMPARE_ROWS.length)
    expect(PROVIDERS).toEqual(['sc','ym','yt','sp','am','dz'])
  })
  it('разделяет поиск, перенос списка, полный поток, качество и регион', () => {
    for (const text of ['Поиск сразу по всем сервисам', 'Перенос плейлистов', 'Прослушивание трека целиком',
      'Качество и обработка звука', 'Доступность по регионам']) {
      const row = COMPARE_ROWS.find(r => r.text === text)!
      if (text.startsWith('Поиск')) {
        expect(row.detail).toContain('SoundCloud')
      } else {
        for (const provider of PROVIDERS) expect(row.cells[provider].source).toBeTruthy()
      }
    }
  })
  it('подтверждённые возможности ведут в справку конкретного сервиса', () => {
    const domains = {
      sc:['help.soundcloud.com'], ym:['www.yandex.ru','alice.yandex.ru','yandex.ru'],
      yt:['support.google.com'], sp:['support.spotify.com'], am:['support.apple.com'], dz:['newsroom-deezer.com'],
    }
    for (const {text,detail,cells} of COMPARE_ROWS) {
      expect(text).not.toMatch(/[—–]|\.$|^$/)
      expect(detail.trim()).not.toBe('')
      expect(Object.keys(cells).sort()).toEqual([...COMPARE_COLUMNS].sort())
      for (const provider of PROVIDERS) {
        const cell = cells[provider]
        expect(STATES[cell.status]).toBeTruthy()
        if (cell.status === 'unknown') {
          expect(cell.source).toBeUndefined()
          continue
        }
        const url = new URL(cell.source!)
        expect(url.protocol).toBe('https:')
        expect(domains[provider]).toContain(url.hostname)
        expect(url.pathname).not.toBe('/')
        if (cell.status === 'paid' || cell.status === 'device') expect(cell.note).toBeTruthy()
      }
    }
  })
  it('нет заранее заданного победителя, пропуск не означает запрет', () => {
    expect(COMPARE_ROWS.some(r => r.cells.sonar.status !== 'yes')).toBe(true)
    expect(COMPARE_ROWS.some(r => PROVIDERS.every(id => r.cells[id].status !== 'unknown'))).toBe(true)
    expect(COMPARE_ROWS.some(r => PROVIDERS.some(id => r.cells[id].status === 'unknown'))).toBe(true)
  })
})
