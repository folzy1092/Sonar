import { describe, expect, it } from 'vitest'
import { splitBuildVersion, versionText, visibleBuild } from './build-version'

describe('splitBuildVersion', () => {
  it('режет +N: версия отдельно, сборка числом', () => {
    expect(splitBuildVersion('0.5.0+12')).toEqual({ version: '0.5.0', build: 12 })
  })

  it('без метки сборки — build null', () => {
    expect(splitBuildVersion('0.4.355')).toEqual({ version: '0.4.355', build: null })
  })

  it('мусор после плюса не принимаем за номер сборки', () => {
    expect(splitBuildVersion('0.5.0+abc')).toEqual({ version: '0.5.0+abc', build: null })
    expect(splitBuildVersion('0.5.0+')).toEqual({ version: '0.5.0+', build: null })
  })

  it('пробелы по краям срезает', () => {
    expect(splitBuildVersion(' 0.5.0+7 ')).toEqual({ version: '0.5.0', build: 7 })
  })
})

describe('versionText', () => {
  const withBuild = 'версия {v}, сборка {b}'
  const plain = 'версия {v}'

  it('с номером сборки — длинный шаблон', () => {
    expect(versionText('0.5.0', 12, withBuild, plain)).toBe('версия 0.5.0, сборка 12')
  })

  it('на публичном экране Windows только версия, у разработчика остается номер сборки', () => {
    const { version, build } = splitBuildVersion('1.1.0+423')
    expect(versionText(version, visibleBuild('windows', build), withBuild, plain)).toBe('версия 1.1.0')
    expect(visibleBuild('windows', build, true)).toBe(423)
    expect(visibleBuild('ios', 1484)).toBe(1484)
  })

  it('без номера — короткий шаблон', () => {
    expect(versionText('0.4.355', null, withBuild, plain)).toBe('версия 0.4.355')
  })
})
