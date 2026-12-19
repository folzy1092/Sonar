import { describe, expect, it } from 'vitest'
import { menuBounds } from './anchored-menu'

const window720 = { top: 0, bottom: 720, left: 0, right: 1280 }

describe('размеры меню звука около кнопки', () => {
  it('внизу открывает вверх и оставляет отступы', () => {
    expect(menuBounds({ top: 660, bottom: 696, right: 1220 }, window720, 340)).toEqual({
      down: false, width: 340, room: 642, gap: 10, inset: -8,
    })
  })

  it('при смещении кнопки вверх и сужении окна переставляет меню вниз и в видимую область', () => {
    expect(menuBounds({ top: 94, bottom: 130, right: 55 }, { top: 0, bottom: 450, left: 0, right: 320 }, 340)).toEqual({
      down: true, width: 304, room: 302, gap: 10, inset: -257,
    })
  })

  it('учитывает отступы visualViewport и не оставляет панель за верхом окна при прокрутке', () => {
    const bounds = menuBounds({ top: 40, bottom: 76, right: 1200 }, { top: 100, bottom: 750, left: 100, right: 900 }, 340)
    expect(bounds).toEqual({ down: true, width: 340, room: 634, gap: 32, inset: 308 })
  })
})
