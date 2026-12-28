import { describe, expect, it } from 'vitest'
import { deviceIcon } from './device-icon'

describe('deviceIcon', () => {
  it('ПК — монитор', () => expect(deviceIcon('windows')).toBe('monitor'))
  it('Mac — монитор', () => expect(deviceIcon('macos')).toBe('monitor'))
  it('веб-сессия сайта — браузер', () => expect(deviceIcon('browser')).toBe('browser'))
  it('телефоны и незнакомая платформа — телефон', () => {
    expect(deviceIcon('ios')).toBe('phone')
    expect(deviceIcon('android')).toBe('phone')
    expect(deviceIcon('unknown')).toBe('phone')
  })
})
