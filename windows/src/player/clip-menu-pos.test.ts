import { describe, expect, it } from 'vitest'
import { clipMenuPos } from './clip-menu-pos'

describe('позиция меню видео', () => {
  it('стоит над кнопкой с зазором 8 px и выровнена по её правому краю', () => {
    expect(clipMenuPos({ top: 680, right: 1100 }, { width: 1280, height: 720 })).toEqual({ bottom: 48, right: 180 })
  })
  it('после ресайза окна кнопка в сетке нижней панели уезжает — отступы другие', () => {
    const before = clipMenuPos({ top: 680, right: 1100 }, { width: 1280, height: 720 })
    // окно сузилось до 1000×600, кнопка стала в 700 px от левого края — меню должно идти за ней
    const after = clipMenuPos({ top: 560, right: 700 }, { width: 1000, height: 600 })
    expect(after).toEqual({ bottom: 48, right: 300 })
    expect(after).not.toEqual(before)
  })
  it('не выходит за края окна', () => {
    expect(clipMenuPos({ top: 2, right: 1285 }, { width: 1280, height: 720 })).toEqual({ bottom: 726, right: 8 })
    expect(clipMenuPos({ top: 800, right: 1280 }, { width: 1280, height: 720 })).toEqual({ bottom: 8, right: 8 })
  })
})
