import { describe, expect, test } from 'vitest'
import { addPoke, blurMask, drift, HOLE_INNER, HOLE_OUTER, makeGrid, orb, play, pokeReach, POKE_LIFE, seek, SEEK_RADIUS, silence, smooth, value, waves } from './field'

describe('поле точек героя', () => {
  test('сетка ровно по центру области', () => {
    const grid = makeGrid(100, 50, 8)
    expect(grid.cols).toBe(12)
    expect(grid.rows).toBe(6)
    expect(grid.originX).toBe(2)
    expect(grid.originY).toBe(1)
  })

  test('smooth зажат в 0…1 и гладкий на краях', () => {
    expect(smooth(-1)).toBe(0)
    expect(smooth(2)).toBe(1)
    expect(smooth(0.5)).toBe(0.5)
  })

  test('течение — не больше 1.5 px, размер 0.8…1', () => {
    for (let t = 0; t < 20; t += 0.7) {
      const d = drift(13, 7, t)
      expect(Math.abs(d.dx)).toBeLessThanOrEqual(1.5)
      expect(Math.abs(d.dy)).toBeLessThanOrEqual(1.5)
      expect(d.scale).toBeGreaterThanOrEqual(0.8)
      expect(d.scale).toBeLessThanOrEqual(1)
    }
  })

  test('касание: до прихода волны и после жизни точка на месте', () => {
    const poke = { x: 0, y: 0, time: 10, kind: 0 }
    expect(play(poke, 400, 0, 10.1)).toEqual({ dx: 0, dy: 0, scale: 1 })
    expect(play(poke, 10, 0, 10 + POKE_LIFE + 0.01)).toEqual({ dx: 0, dy: 0, scale: 1 })
    const moving = play(poke, 10, 0, 10.1)
    expect(moving.dx).not.toBe(0)
  })

  test('фигуры дают яркость 0…1', () => {
    for (let t = 0; t < 30; t += 1.3) {
      expect(orb(0, 0, t)).toBeGreaterThanOrEqual(0)
      expect(orb(0, 0, t)).toBeLessThanOrEqual(1)
      expect(orb(2, 2, t)).toBe(0)
      expect(waves(0, 0, 1.5, t)).toBeLessThanOrEqual(1)
    }
  })

  test('углы поля растворяются в ноль', () => {
    const grid = makeGrid(320, 320, 8)
    const logo = new Float32Array(grid.cols * grid.rows).fill(1)
    expect(value(0, 0, grid, logo, 0)).toBeLessThan(0.05)
    expect(value(grid.cols - 1, grid.rows - 1, grid, logo, 0)).toBeLessThan(0.05)
    expect(value(grid.cols / 2, grid.rows / 2, grid, logo, 0)).toBeGreaterThan(0.7)
  })

  test('размытие маски даёт мягкий край, но держит середину', () => {
    const hits = new Float32Array(25)
    hits[12] = 1
    const out = blurMask(hits, 5, 5)
    expect(out[12]).toBeCloseTo(Math.min(1, (4 / 12) * 1.25))
    expect(out[11]).toBeGreaterThan(0)
    expect(out[0]).toBe(0)
  })
})

describe('тычки героя не множат работу кадра (PACK_1 §6.4)', () => {
  const poke = (time: number) => ({ x: 0, y: 0, time, kind: 0 })

  test('живых не больше трёх — новый вытесняет самый старый', () => {
    let list = [poke(0)]
    for (let i = 1; i < 6; i++) list = addPoke(list, poke(i))
    expect(list.map((p) => p.time)).toEqual([3, 4, 5])
  })

  test('волна растёт со временем; за её краем тычок точку не трогает', () => {
    const p = poke(1)
    expect(pokeReach(p, 1)).toBe(0)
    const r = pokeReach(p, 1.5)
    expect(r).toBeGreaterThan(0)
    expect(play(p, r + 50, 0, 1.5)).toEqual(play(p, 10_000, 0, 1.5))
  })
})

describe('поле 404 «сигнал потерян»', () => {
  const grid = makeGrid(800, 400, 8)
  test('в центре дыра — точек нет', () => {
    for (let t = 0; t < 10; t += 0.9) expect(silence(Math.floor(grid.cols / 2), Math.floor(grid.rows / 2), grid, t)).toBe(0)
  })
  test('снаружи дыры тихо: яркость 0…0.6, не ноль', () => {
    for (let t = 0; t < 10; t += 0.9) {
      const v = silence(2, 2, grid, t)
      expect(v).toBeGreaterThan(0)
      expect(v).toBeLessThanOrEqual(0.6)
    }
  })
  test('радиусы дыры по порядку', () => {
    expect(HOLE_INNER).toBeLessThan(HOLE_OUTER)
  })
})

describe('seek — точки ищут сигнал вокруг указателя (404)', () => {
  test('рядом с указателем ярче, за радиусом — ничего', () => {
    const p = { col: 10, row: 10 }
    expect(seek(30, 10, p, 1)).toBe(0)
    expect(seek(10 + SEEK_RADIUS, 10, p, 1)).toBe(0)
    let near = 0
    let far = 0
    for (let t = 0; t < 3; t += 0.05) {
      near = Math.max(near, seek(11, 10, p, t))
      far = Math.max(far, seek(10 + SEEK_RADIUS - 1, 10, p, t))
    }
    expect(near).toBeGreaterThan(far)
    expect(near).toBeLessThanOrEqual(0.95)
  })

  test('дыра в центре остаётся тихой даже под указателем', () => {
    const grid = makeGrid(800, 400, 8)
    const mid = { col: Math.floor(grid.cols / 2), row: Math.floor(grid.rows / 2) }
    for (let t = 0; t < 5; t += 0.7) expect(silence(mid.col, mid.row, grid, t, mid)).toBe(0)
    let lifted = false
    for (let t = 0; t < 3; t += 0.1) if (silence(2, 2, grid, t, { col: 2, row: 2 }) > silence(2, 2, grid, t)) lifted = true
    expect(lifted).toBe(true)
  })
})
