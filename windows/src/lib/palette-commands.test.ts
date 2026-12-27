import { afterEach, expect, it, vi } from 'vitest'
import { api, type Track } from './api'
import { comboFrom, conflictingShortcut, keyboardCode, reservedScaleShortcut } from './hotkeys-core'
import { hotkeys } from './hotkeys.svelte'
import { settings, DEFAULTS } from './settings.svelte'
import { quick } from './quick.svelte'
import { player } from '../player/player.svelte'

afterEach(() => {
  player.tracks = []
  player.playing = false
  quick.hide()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

it.each([
  ['KeyK', 'л', 'KeyK'], ['', 'Л', 'KeyK'], ['Unidentified', 'ф', 'KeyA'], ['', 'і', 'KeyS'],
  ['', 'ю', 'Period'], ['', '3', 'Digit3'], ['', ' ', 'Space'], ['', 'ArrowDown', 'ArrowDown'],
  ['', 'Dead', ''], ['', 'Unidentified', ''],
])('виртуальная и обычная раскладки %s %s', (code, key, expected) => {
  expect(keyboardCode({ code, key })).toBe(expected)
  expect(comboFrom({ code, key, ctrlKey: true, altKey: false, metaKey: false, shiftKey: false }))
    .toBe(expected ? 'Ctrl+' + expected : null)
})

it('сверяет назначение и восстановление с быстрым окном, другой командой и масштабом', () => {
  const map = DEFAULTS['hotkeys.map']
  const quick = DEFAULTS['hotkeys.quick']
  expect(conflictingShortcut(map, quick, 'queue', quick)).toBe('Быстрое окно')
  expect(conflictingShortcut(map, quick, 'quick', map.queue)).toBe('Очередь')
  expect(conflictingShortcut(map, quick, 'queue', map.queue)).toBeNull()
  expect(conflictingShortcut(map, quick, 'queue', '')).toBeNull()
  expect(reservedScaleShortcut('Ctrl+Digit0')).toBe(true)
  expect(reservedScaleShortcut('Ctrl+Shift+Equal')).toBe(true)
  expect(reservedScaleShortcut('Ctrl+Alt+Equal')).toBe(false)
})

it.each(['INPUT','TEXTAREA','SELECT','DIV'])('сочетания с Ctrl оставляют ввод в %s', tagName => {
  class Field {
    tagName = tagName
    isContentEditable = tagName === 'DIV'
  }
  vi.stubGlobal('HTMLElement',Field)
  const run = vi.spyOn(hotkeys,'run').mockImplementation(() => {})
  const preventDefault = vi.fn()
  expect(hotkeys.handleKey({ key: 'й', code: 'KeyQ', ctrlKey: true,
    target: new Field(), preventDefault } as unknown as KeyboardEvent)).toBe(false)
  expect(run).not.toHaveBeenCalled()
  expect(preventDefault).not.toHaveBeenCalled()
})

it('палитра меняет команды при запуске трека, читает переназначение, сохраняет только ID', () => {
  const saved = vi.spyOn(api,'setSetting').mockResolvedValue(undefined)
  const items = () => quick.sections.flatMap(s => s.items)
  expect(items().some(i => i.action === 'like')).toBe(false)
  player.tracks = [{ref:'local:x',title:'Строка',artist:'Тест'} as Track]
  player.order = [0]
  player.pos = 0
  player.playing = true
  expect(items().find(i => i.action === 'toggle')?.title).toBe('Пауза')
  expect(items().find(i => i.action === 'like')?.sub).toBe('Строка · Тест')
  hotkeys.set('like','Ctrl+KeyX')
  expect(items().find(i => i.action === 'like')?.shortcut).toBe('Ctrl+X')
  quick.toggleFavorite('like')
  expect(saved).toHaveBeenLastCalledWith('hotkeys.favorites',['like'])
  expect(items()[0]).toMatchObject({ action:'like', group:'favorites' })
  expect(items().filter(i => i.action === 'like')).toHaveLength(1)
  quick.toggleFavorite('like')
  expect(settings.get('hotkeys.favorites')).toEqual([])
})
