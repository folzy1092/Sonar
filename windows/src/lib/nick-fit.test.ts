import { describe, expect, it } from 'vitest'
import { NICK_FONTS } from './profile-look'
import { nickFitScale, nickMinScale, NICK_SHORT } from './nick-fit'

describe('nick-fit', () => {
  it('влезает — кегль не трогаем', () => {
    expect(nickFitScale(200, 150, 5, 34)).toBe(1)
    expect(nickFitScale(200, 200.4, 5, 34)).toBe(1)
  })

  it('не влезает — масштаб по ширине, с запасом', () => {
    const s = nickFitScale(100, 200, 5, 34)
    expect(s).toBeLessThan(0.5)
    expect(s).toBeGreaterThan(0.4)
    // после масштабирования ширина укладывается
    expect(200 * s).toBeLessThanOrEqual(100)
  })

  it('короткий ник (до 12 знаков) не режется: границы почти нет', () => {
    expect(nickMinScale(NICK_SHORT, 34)).toBe(0.25)
    expect(nickMinScale(5, 22)).toBe(0.25)
    // «folzy» в самом широком шрифте в узкой колонке: ~1.1 em на знак → 5.5 em + поля 1 em при кегле 34
    const natural = 6.5 * 34
    const box = 120
    const s = nickFitScale(box, natural, 5, 34)
    expect(natural * s).toBeLessThanOrEqual(box)
  })

  it('длинный ник упирается в минимум, дальше — многоточие', () => {
    expect(nickMinScale(13, 34)).toBe(0.5)
    expect(nickMinScale(13, 22)).toBeCloseTo(14 / 22)
    expect(nickMinScale(30, 14)).toBe(1)
    expect(nickFitScale(50, 1000, 20, 34)).toBe(0.5)
  })

  it('мусорные размеры — 1', () => {
    expect(nickFitScale(0, 100, 5, 34)).toBe(1)
    expect(nickFitScale(100, 0, 5, 34)).toBe(1)
    expect(nickFitScale(NaN, 100, 5, 34)).toBe(1)
  })

  it('каждый шрифт ника проходит расчёт для «folzy» во всех кеглях шапки', () => {
    // средняя ширина знака в em у шрифтов ника (с запасом сверху): Press Start 2P — 1 em, Dela/Unbounded — ~0.85
    const emPerChar: Record<string, number> = { default: 0.62, caveat: 0.45, marck: 0.5, pacifico: 0.65, lobster: 0.55, amatic: 0.4, pixel: 0.6, retro: 1, russo: 0.65, unbounded: 0.85, tektur: 0.6, dela: 0.85 }
    for (const f of NICK_FONTS) {
      for (const size of [22, 28, 34]) {
        const natural = (5 * emPerChar[f.id] + 1) * size // +1 em — поля под неон
        const box = 110
        const s = nickFitScale(box, natural, 5, size)
        expect(natural * s, `${f.id} ${size}px`).toBeLessThanOrEqual(box + 0.5) // 0.5 px — допуск «уже влезает»
        expect(s).toBeGreaterThanOrEqual(0.25)
      }
    }
  })
})
