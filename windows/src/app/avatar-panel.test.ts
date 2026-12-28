import { describe, expect, it } from 'vitest'
import { friendRows, hasUnread, PANEL_ROWS, panelPosition, stamp, type AnchorRect } from './avatar-panel'
import type { NowFriend } from '../lib/friends-core'

const friend = (name: string, playing: boolean): NowFriend =>
  ({
    user: { username: name, display_name: name },
    now_playing: playing ? { title: 'T', artist: 'A', position_ms: 0, updated_at: 0 } : null,
    presence: null,
    device: null,
  }) as unknown as NowFriend

const member = (name: string) => ({ username: name, display_name: name, avatar_url: null, since: 0 })
const online = (name: string, on: boolean): NowFriend =>
  ({ ...friend(name, false), presence: { online: on, seen_at: 0 } }) as unknown as NowFriend
const names = (rows: { user: { username: string } }[]) => rows.map((r) => r.user.username)

describe('friendRows', () => {
  it('играющие идут первыми, потом остальные друзья', () => {
    const rows = friendRows([friend('a', false), friend('b', true)], [member('c'), member('d')], 10)
    expect(names(rows)).toEqual(['b', 'a', 'c', 'd'])
  })
  it('без повторов по нику', () => {
    const rows = friendRows([friend('a', true)], [member('a'), member('b'), member('b')], 10)
    expect(names(rows)).toEqual(['a', 'b'])
  })
  it('режет по лимиту, по умолчанию PANEL_ROWS', () => {
    const many = ['a', 'b', 'c', 'd', 'e'].map((n) => friend(n, true))
    expect(friendRows(many, [])).toHaveLength(PANEL_ROWS)
    expect(names(friendRows(many, [], 2))).toEqual(['a', 'b'])
  })
  it('лимит заполняют играющие, остальным места нет', () => {
    const rows = friendRows(['a', 'b', 'c'].map((n) => friend(n, true)), [member('z')])
    expect(names(rows)).toEqual(['a', 'b', 'c'])
  })
  it.each(['windows', 'macos', 'ios', 'android', null] as const)('показывает текущий трек друга и его статус при device=%s', (device) => {
    const [p, q] = friendRows([{ ...friend('p', true), device }], [member('q')], 10)
    expect(p.track).toEqual({ title: 'T', artist: 'A' })
    expect(p.online).toBe(true)
    expect(q.track).toBeNull()
    expect(q.online).toBe(false)
  })
  it('из остальных друзей сначала те, кто в сети', () => {
    const rows = friendRows([online('off', false), online('on', true)], [member('x')], 10)
    expect(names(rows)).toEqual(['on', 'off', 'x'])
  })
  it('список друзей ещё не загружен — только то, что есть в now', () => {
    expect(names(friendRows([friend('a', false)], null, 10))).toEqual(['a'])
  })
  it('не меняет исходные списки', () => {
    const now = [friend('a', false), friend('b', true)]
    friendRows(now, [member('c')])
    expect(names(now)).toEqual(['a', 'b'])
  })
  it('пусто — пусто', () => {
    expect(friendRows([], [])).toEqual([])
    expect(friendRows([], null)).toEqual([])
  })
})

describe('hasUnread', () => {
  it('нули — точки нет', () => {
    expect(hasUnread(0, 0)).toBe(false)
  })
  it('ЛС или приглашение зажигают точку', () => {
    expect(hasUnread(2, 0)).toBe(true)
    expect(hasUnread(0, 1)).toBe(true)
  })
})

describe('panelPosition', () => {
  const view = { width: 1280, height: 800 }
  const W = 352
  const box = (p: { left: number; top: number | null; bottom: number | null; maxHeight: number }) => ({
    left: p.left,
    right: p.left + W,
    top: p.top ?? view.height - (p.bottom ?? 0) - p.maxHeight,
    bottom: p.bottom === null ? (p.top ?? 0) + p.maxHeight : view.height - p.bottom,
  })
  const apart = (a: AnchorRect, p: AnchorRect) => a.right <= p.left || a.left >= p.right || a.bottom <= p.top || a.top >= p.bottom
  const inside = (p: AnchorRect) => p.left >= 0 && p.right <= view.width && p.top >= 0 && p.bottom <= view.height

  const anchors: AnchorRect[] = [
    { left: 1200, right: 1240, top: 10, bottom: 50 },
    { left: 20, right: 60, top: 10, bottom: 50 },
    { left: 10, right: 60, top: 700, bottom: 750 },
    { left: 1230, right: 1270, top: 760, bottom: 798 },
    { left: 600, right: 640, top: 380, bottom: 420 },
  ]
  // below / above осмысленны, пока по вертикали есть куда встать (хотя бы 100px)
  const hasRoom = (placement: string, a: AnchorRect) =>
    placement === 'below' ? a.bottom <= view.height - 100 : placement === 'above' ? a.top >= 100 : true
  for (const placement of ['below', 'above', 'right', 'left'] as const) {
    it(`${placement}: панель в окне и не накрывает якорь`, () => {
      for (const a of anchors.filter((x) => hasRoom(placement, x))) {
        const p = box(panelPosition(a, placement, view, W))
        expect(inside(p), JSON.stringify(a)).toBe(true)
        expect(apart(a, p), JSON.stringify(a)).toBe(true)
      }
    })
  }

  it('below: правый край панели у правого края якоря, под ним с зазором', () => {
    const p = panelPosition({ left: 1200, right: 1240, top: 10, bottom: 50 }, 'below', view, W)
    expect(p.left + W).toBe(1240)
    expect(p.top).toBe(58)
    expect(p.bottom).toBeNull()
    expect(p.maxHeight).toBe(800 - 58 - 8)
  })
  it('below: упирается в левый край окна', () => {
    expect(panelPosition({ left: 20, right: 60, top: 10, bottom: 50 }, 'below', view, W).left).toBe(8)
  })
  it('below: якорь выше окна — сверху не меньше зазора', () => {
    expect(panelPosition({ left: 100, right: 140, top: -40, bottom: -20 }, 'below', view, W).top).toBe(8)
  })
  it('above: над якорем с зазором, высота — до верха окна', () => {
    const p = panelPosition({ left: 1200, right: 1240, top: 700, bottom: 750 }, 'above', view, W)
    expect(p.left + W).toBe(1240)
    expect(p.top).toBeNull()
    expect(p.bottom).toBe(800 - 700 + 8)
    expect(p.maxHeight).toBe(700 - 16)
  })
  it('right: справа от якоря с зазором, якорь внизу — низ у низа якоря', () => {
    const p = panelPosition({ left: 10, right: 60, top: 700, bottom: 750 }, 'right', view, W)
    expect(p.left).toBe(68)
    expect(p.bottom).toBe(50)
    expect(p.top).toBeNull()
    expect(p.maxHeight).toBe(800 - 50 - 8)
  })
  it('right: якорь вверху — верх у верха якоря', () => {
    const p = panelPosition({ left: 10, right: 60, top: 100, bottom: 140 }, 'right', view, W)
    expect(p.top).toBe(100)
    expect(p.bottom).toBeNull()
    expect(p.maxHeight).toBe(800 - 100 - 8)
  })
  it('right: якорь у самого низа окна — отступ снизу не меньше зазора', () => {
    expect(panelPosition({ left: 10, right: 60, top: 780, bottom: 800 }, 'right', view, W).bottom).toBe(8)
  })
  it('right: справа нет места — встаёт слева от якоря', () => {
    const p = panelPosition({ left: 1100, right: 1200, top: 700, bottom: 750 }, 'right', view, W)
    expect(p.left).toBe(1100 - W - 8)
  })
  it('left: слева от якоря с зазором', () => {
    const p = panelPosition({ left: 1000, right: 1040, top: 100, bottom: 140 }, 'left', view, W)
    expect(p.left).toBe(1000 - W - 8)
    expect(p.top).toBe(100)
  })
  it('left: слева нет места — встаёт справа от якоря', () => {
    const p = panelPosition({ left: 10, right: 60, top: 100, bottom: 140 }, 'left', view, W)
    expect(p.left).toBe(68)
  })
  it('в узком окне left зажат границами окна', () => {
    const p = panelPosition({ left: 100, right: 140, top: 100, bottom: 140 }, 'right', { width: 400, height: 800 }, W)
    expect(p.left).toBe(400 - W - 8)
  })
})

describe('stamp', () => {
  const noon = new Date(2026, 11, 10, 12, 30).getTime()
  it('сегодня — время', () => {
    const early = new Date(2026, 11, 10, 8, 5).getTime()
    expect(stamp(early, noon)).toBe(new Date(early).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }))
  })
  it('раньше — дата, не время', () => {
    const old = new Date(2026, 11, 1, 8, 5).getTime()
    expect(stamp(old, noon)).toBe(new Date(old).toLocaleDateString([], { day: 'numeric', month: 'short' }))
  })
})

describe('stamp по языку', () => {
  it('формат берёт переданный язык', () => {
    const noon = new Date(2026, 11, 11, 12, 0).getTime()
    const old = new Date(2026, 11, 1, 9, 30).getTime()
    expect(stamp(old, noon, 'ru')).toBe(new Date(old).toLocaleDateString('ru', { day: 'numeric', month: 'short' }))
  })
})
