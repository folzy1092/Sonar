// Голый пробел (hotkeys.svelte.ts `handleSpace`) — «Играть / пауза», но не там, где он «нажимает выбранное»:
// выпадающий список SonarSelect (кнопка и сам список) и меню/подтверждения.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { hotkeys } from './hotkeys.svelte'
import { player } from '../player/player.svelte'

/** Узел с атрибутами и родителем; `closest` понимает тег и атрибут с необязательным значением. */
class FakeElement {
  constructor(public tagName: string, public attrs: Record<string, string> = {}, public parent: FakeElement | null = null) {}
  isContentEditable = false
  private is(sel: string): boolean {
    const m = /^([a-z]*)\[([a-z-]+)(?:="([^"]*)")?\]$/i.exec(sel.trim())
    if (!m) return false
    return (!m[1] || this.tagName.toLowerCase() === m[1]) && (m[3] === undefined ? m[2] in this.attrs : this.attrs[m[2]] === m[3])
  }
  closest(selector: string): FakeElement | null {
    const parts = selector.split(',')
    for (let n: FakeElement | null = this; n; n = n.parent) if (parts.some(p => n.is(p))) return n
    return null
  }
}

function space(target: FakeElement) {
  const e = { code: 'Space', key: ' ', ctrlKey: false, altKey: false, metaKey: false, shiftKey: false, repeat: false,
    isComposing: false, target, preventDefault: vi.fn(), stopPropagation: vi.fn() }
  return { e, handled: hotkeys.handleSpace(e as unknown as KeyboardEvent) }
}

beforeEach(() => {
  vi.stubGlobal('Element', FakeElement)
  vi.stubGlobal('HTMLElement', FakeElement)
})
afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('пробел и выпадающие списки', () => {
  it('на кнопке SonarSelect и внутри списка пробел не ставит трек на паузу', () => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const trigger = new FakeElement('BUTTON', { 'aria-haspopup': 'listbox' })
    const list = new FakeElement('DIV', { role: 'listbox' })
    const option = new FakeElement('BUTTON', { role: 'option' }, list)
    for (const target of [trigger, list, option]) {
      const { e, handled } = space(target)
      expect(handled).toBe(false)
      expect(e.preventDefault).not.toHaveBeenCalled()
    }
    expect(toggle).not.toHaveBeenCalled()
  })

  it('меню и подтверждение — тоже не трогаем', () => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const menu = new FakeElement('DIV', { role: 'menu' })
    const item = new FakeElement('BUTTON', { role: 'menuitem' }, menu)
    expect(space(item).handled).toBe(false)
    expect(toggle).not.toHaveBeenCalled()
  })

  it.each(['lyrics', 'blend', 'eq', 'speed', 'sleep', 'wave', 'settings'])('пробел внутри локальной панели %s обрабатывает сама кнопка', (kind) => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const menu = new FakeElement('DIV', { role: 'dialog', 'data-local-menu': kind })
    const button = new FakeElement('BUTTON', {}, menu)
    const { e, handled } = space(button)
    expect(handled).toBe(false)
    expect(hotkeys.handleKey(e as unknown as KeyboardEvent)).toBe(false)
    expect(e.preventDefault).not.toHaveBeenCalled()
    expect(toggle).not.toHaveBeenCalled()
  })

  it('пробел на выбираемой строке очереди не перехватывается даже в фазе захвата окна', () => {
    const { e, handled } = space(new FakeElement('DIV', { role: 'button' }, new FakeElement('DIV', { 'data-queue-selection-keys': '' })))
    expect(handled).toBe(false)
    expect(hotkeys.handleKey(e as unknown as KeyboardEvent)).toBe(false)
    expect(e.preventDefault).not.toHaveBeenCalled()
  })

  it('пробел при выборе строк карточки не включает воспроизведение', () => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const picker = new FakeElement('DIV', { 'data-lyric-card-selection-keys': '' })
    const { e, handled } = space(new FakeElement('BUTTON', { 'aria-pressed': 'false' }, picker))
    expect(handled).toBe(false)
    expect(hotkeys.handleKey(e as unknown as KeyboardEvent)).toBe(false)
    expect(e.preventDefault).not.toHaveBeenCalled()
    expect(toggle).not.toHaveBeenCalled()
  })

  it.each(['dialog', 'menu', 'listbox'])('пробел открывает локальное меню %s вместо паузы', (kind) => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const { e, handled } = space(new FakeElement('BUTTON', { 'aria-haspopup': kind }))
    expect(handled).toBe(false)
    expect(hotkeys.handleKey(e as unknown as KeyboardEvent)).toBe(false)
    expect(e.preventDefault).not.toHaveBeenCalled()
    expect(toggle).not.toHaveBeenCalled()
  })

  it('обычная кнопка полноэкранного плеера — «Играть / пауза» (клик пробелом гасится)', () => {
    const toggle = vi.spyOn(player, 'toggle').mockImplementation(() => {})
    const { e, handled } = space(new FakeElement('BUTTON', {}, new FakeElement('DIV', { role: 'dialog' })))
    expect(handled).toBe(true)
    expect(e.preventDefault).toHaveBeenCalled()
    expect(toggle).toHaveBeenCalledTimes(1)
  })
})

it('T06 · SMTC, трей и горячие клавиши передают ровно одну команду комнате', () => {
  const context = player.context, hook = player.roomCommandHook
  const calls = vi.fn()
  try {
    player.context = 'room:transport'
    player.roomCommandHook = calls
    for (const action of ['next','previous','toggle','stop','play','seek:1500']) player.mediaControl(action)
    for (const action of ['next','prev','toggle']) hotkeys.run(action)
    expect(calls.mock.calls.map(([room,...args]) => {
      expect(room).toBe('room:transport')
      return args
    })).toEqual([['next'],['prev'],['toggle'],['pause'],['play'],['seek',1500],['next'],['prev'],['toggle']])
  } finally {
    player.context = context
    player.roomCommandHook = hook
  }
})
