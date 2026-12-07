import { describe, expect, it } from 'vitest'
import { allowedChannels, channelSetting, showChannelPicker, updateChannel } from './beta'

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
