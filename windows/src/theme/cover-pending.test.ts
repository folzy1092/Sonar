import { describe, expect, it } from 'vitest'
import { coverPending } from './theme.svelte'

describe('тема успевает за обложкой (PACK_1 §7а)', () => {
  it('новая обложка без цвета — сразу нейтральная, известная — сразу её цвет', () => {
    expect(coverPending(true, 'https://c/new.jpg', () => false)).toBe(true)
    expect(coverPending(true, 'https://c/old.jpg', () => true)).toBe(false)
    expect(coverPending(true, null, () => false)).toBe(false)
    expect(coverPending(false, 'https://c/new.jpg', () => false)).toBe(false)
  })
})
