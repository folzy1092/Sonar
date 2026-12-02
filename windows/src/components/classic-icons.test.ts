// Значки «Классики» (scripts/gen-classic-icons.mjs): каждое имя — наше (`icons.ts`), тело — SVG без внешнего <svg>.
import { describe, expect, it } from 'vitest'
import { classicIcons } from './classic-icons'
import { icons } from './icons'

describe('classic-icons', () => {
  it('только наши имена и непустые тела', () => {
    const names = Object.keys(classicIcons)
    expect(names.length).toBeGreaterThan(40)
    for (const name of names) {
      expect(name in icons, name).toBe(true)
      const icon = classicIcons[name]!
      expect(icon.line).toMatch(/^<(path|circle|rect|line|polyline|g)\b/)
      expect(icon.line).not.toContain('<svg')
    }
  })

  it('у сердца есть залитый вариант', () => {
    expect(classicIcons.heart?.fill).toContain('fill="currentColor"')
  })
})
