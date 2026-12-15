import { describe, expect, it } from 'vitest'
import { ADDS, KEEPS } from './together'

const ALL = [...KEEPS, ...ADDS]

describe('блок «Сервисы те же, плеер один»', () => {
  it('списки не пустые', () => {
    expect(KEEPS.length).toBeGreaterThan(0)
    expect(ADDS.length).toBeGreaterThan(0)
  })

  it('все строки уникальны', () => {
    expect(new Set(ALL).size).toBe(ALL.length)
  })

  it('нет длинных тире', () => {
    for (const s of ALL) expect(s, s).not.toMatch(/[—–]/)
  })

  it('ни одна строка не кончается точкой', () => {
    for (const s of ALL) expect(s.trim().endsWith('.'), s).toBe(false)
  })

  it('все четыре сервиса названы в одном пункте «Добавляет Sonar»', () => {
    const names = ['SoundCloud', 'Яндекс', 'YouTube Music', 'Spotify']
    expect(ADDS.some((s) => names.every((n) => s.includes(n)))).toBe(true)
  })
})
