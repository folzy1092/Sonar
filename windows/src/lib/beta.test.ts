import { describe, expect, it } from 'vitest'
import { allowedChannels, channelSetting, channelSource, channelsToRemember, knownRights, showChannelPicker, updateChannel } from './beta'

const user = (build_channels: unknown) => ({ build_channels })

describe('allowedChannels: права с сервера', () => {
  it('три вида прав — как пришли', () => {
    expect(allowedChannels(user(['dev', 'beta', 'release']))).toEqual(['dev', 'beta', 'release'])
    expect(allowedChannels(user(['beta', 'release']))).toEqual(['beta', 'release'])
    expect(allowedChannels(user(['release']))).toEqual(['release'])
  })
  it('нет поля, не вошёл, не массив — только релиз', () => {
    for (const u of [null, undefined, {}, user(undefined), user(null), user('dev'), user({ 0: 'dev' }), user(5)]) {
      expect(allowedChannels(u)).toEqual(['release'])
    }
  })
  it('мусор в массиве отбрасывается, порядок и повторы нормализуются', () => {
    expect(allowedChannels(user(['release', 'dev', 'dev', 'beta']))).toEqual(['dev', 'beta', 'release'])
    expect(allowedChannels(user(['nightly', 3, null, 'beta']))).toEqual(['beta'])
    expect(allowedChannels(user([]))).toEqual(['release'])
    expect(allowedChannels(user(['nightly', 3]))).toEqual(['release'])
  })
})

describe('updateChannel: выбранный канал, но не выше прав', () => {
  it('настройка → канал при полных правах', () => {
    const all = user(['dev', 'beta', 'release'])
    expect(updateChannel('dev', all)).toBe('dev')
    expect(updateChannel('beta', all)).toBe('beta')
    expect(updateChannel('stable', all)).toBe('release')
  })
  it('dev выбран, а права только beta — beta', () => {
    expect(updateChannel('dev', user(['beta', 'release']))).toBe('beta')
  })
  it('beta или dev выбраны, а прав нет — релиз', () => {
    expect(updateChannel('beta', user(['release']))).toBe('release')
    expect(updateChannel('dev', user(['release']))).toBe('release')
    expect(updateChannel('beta', null)).toBe('release')
    expect(updateChannel('dev', undefined)).toBe('release')
  })
  it('выбран канал ниже прав — берём выбранный', () => {
    expect(updateChannel('beta', user(['dev', 'beta', 'release']))).toBe('beta')
    expect(updateChannel('stable', user(['beta', 'release']))).toBe('release')
  })
  it('неизвестное значение настройки — релиз', () => {
    for (const s of [undefined, null, '', 'nightly', 1, 'DEV']) expect(updateChannel(s, user(['dev', 'beta', 'release']))).toBe('release')
  })
})

describe('showChannelPicker', () => {
  it('есть из чего выбирать — показываем', () => {
    expect(showChannelPicker(user(['dev', 'beta', 'release']))).toBe(true)
    expect(showChannelPicker(user(['beta', 'release']))).toBe(true)
  })
  it('только релиз, мусор, без входа — нет', () => {
    for (const u of [user(['release']), user('dev'), {}, null, undefined]) expect(showChannelPicker(u)).toBe(false)
  })
})

describe('channelSetting', () => {
  it('релиз хранится как stable', () => {
    expect(channelSetting('release')).toBe('stable')
    expect(channelSetting('beta')).toBe('beta')
    expect(channelSetting('dev')).toBe('dev')
  })
})

describe('knownRights: права без сервера (docs/UPDATE_CHANNELS.md)', () => {
  it('у пользователя есть список из /me — он главнее сохранённого', () => {
    expect(knownRights(user(['release']), ['dev', 'beta', 'release'])).toEqual(user(['release']))
  })
  it('сервер не ответил (пользователя нет или без поля) — сохранённый список, «Только мне» остаётся', () => {
    const rights = knownRights(null, ['dev', 'beta', 'release'])
    expect(allowedChannels(rights)).toEqual(['dev', 'beta', 'release'])
    expect(updateChannel('dev', rights)).toBe('dev')
    expect(showChannelPicker(knownRights({ id: 'a' } as { build_channels?: unknown }, ['dev', 'release']))).toBe(true)
  })
  it('нет ни ответа, ни сохранённого (после выхода список пуст) — только релиз', () => {
    for (const cached of [[], null, undefined, 'dev', 5]) {
      expect(allowedChannels(knownRights(null, cached))).toEqual(['release'])
      expect(updateChannel('dev', knownRights(null, cached))).toBe('release')
    }
  })
})

describe('channelsToRemember', () => {
  it('сохраняется нормализованный список из ответа /me', () => {
    expect(channelsToRemember(user(['release', 'dev', 'beta']))).toEqual(['dev', 'beta', 'release'])
    expect(channelsToRemember(user(['release']))).toEqual(['release'])
  })
  it('поля в ответе нет — сохранённое не трогаем', () => {
    expect(channelsToRemember({})).toBeNull()
    expect(channelsToRemember(null)).toBeNull()
  })
})

describe('channelSource', () => {
  it('«Только мне» — отдельная лента выбора владельца', () => {
    expect(channelSource('dev')).toBe('selected')
    expect(channelSource('beta')).toBe('server')
    expect(channelSource('release')).toBe('server')
  })
})
