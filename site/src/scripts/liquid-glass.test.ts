import { describe, expect, it } from 'vitest'
import { bezelStrength, buildDisplacementMap, hasElementChanges, resolveRadius, supportsBackdropUrl } from './liquid-glass'

describe('какие правки DOM вызывают пересканирование', () => {
  const rec = (added: number[], removed: number[] = []) =>
    ({
      addedNodes: added.map((nodeType) => ({ nodeType })),
      removedNodes: removed.map((nodeType) => ({ nodeType })),
    }) as unknown as MutationRecord
  it('элементы — да; текстовые узлы и комментарии — нет', () => {
    expect(hasElementChanges([rec([1])])).toBe(true)
    expect(hasElementChanges([rec([], [1])])).toBe(true)
    expect(hasElementChanges([rec([3]), rec([], [3, 8])])).toBe(false)
    expect(hasElementChanges([])).toBe(false)
  })
})

function px(map: ReturnType<typeof buildDisplacementMap>, x: number, y: number): [number, number] {
  const i = (y * map.width + x) * 4
  return [map.data[i] ?? -1, map.data[i + 1] ?? -1]
}

describe('карта смещения жидкого стекла', () => {
  const map = buildDisplacementMap(120, 60, 20, 16)

  it('середина нейтральная, смещения нет', () => {
    expect(px(map, 60, 30)).toEqual([128, 128])
  })

  it('у левого края пиксель смещается вправо, у правого — влево', () => {
    expect(px(map, 0, 30)[0]).toBeGreaterThan(128)
    expect(px(map, 119, 30)[0]).toBeLessThan(128)
    expect(px(map, 0, 30)[1]).toBe(128)
  })

  it('у верхнего края пиксель смещается вниз, у нижнего — вверх', () => {
    expect(px(map, 60, 0)[1]).toBeGreaterThan(128)
    expect(px(map, 60, 59)[1]).toBeLessThan(128)
  })

  it('в углу смещение идёт по диагонали к центру', () => {
    const [r, g] = px(map, 6, 6)
    expect(r).toBeGreaterThan(128)
    expect(g).toBeGreaterThan(128)
  })

  it('сила смещения падает от края к середине', () => {
    expect(bezelStrength(0)).toBe(1)
    expect(bezelStrength(1)).toBe(0)
    expect(bezelStrength(0.2)).toBeGreaterThan(bezelStrength(0.6))
  })

  it('непрозрачная: альфа 255, синий 128', () => {
    expect(map.data[2]).toBe(128)
    expect(map.data[3]).toBe(255)
    expect(map.data.length).toBe(120 * 60 * 4)
  })
})

describe('радиус скругления', () => {
  it('пиксели, проценты и «бесконечный» радиус', () => {
    expect(resolveRadius('12px', 200, 48)).toBe(12)
    expect(resolveRadius('999px', 200, 48)).toBe(24)
    expect(resolveRadius('50%', 100, 40)).toBe(20)
    expect(resolveRadius('', 100, 40)).toBe(0)
  })
})

describe('поддержка url() в backdrop-filter', () => {
  const nav = (userAgent: string, userAgentData?: unknown) => ({ userAgent, userAgentData }) as unknown as Navigator
  it('Chromium — да; Firefox, Safari и iOS-«Chrome» — нет', () => {
    expect(supportsBackdropUrl(nav('', {}))).toBe(true)
    expect(supportsBackdropUrl(nav('Mozilla/5.0 Chrome/131.0 Safari/537.36'))).toBe(true)
    expect(supportsBackdropUrl(nav('Mozilla/5.0 Chrome/131.0 Safari/537.36 Edg/131.0'))).toBe(true)
    expect(supportsBackdropUrl(nav('Mozilla/5.0 Gecko/20100101 Firefox/133.0'))).toBe(false)
    expect(supportsBackdropUrl(nav('Mozilla/5.0 (Macintosh) Version/18.0 Safari/605.1.15'))).toBe(false)
    expect(supportsBackdropUrl(nav('Mozilla/5.0 (iPhone) CriOS/131.0 Mobile Safari/604.1'))).toBe(false)
  })
})
