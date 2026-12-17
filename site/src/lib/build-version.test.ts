import { describe, expect, it } from 'vitest'
import { LANGS, translate } from '../i18n'
import { splitBuildVersion, versionText } from './build-version'
import { optionLabel, parseSiteBuilds } from './builds-live'
import { parseAndroidManifest, parseIosManifest, parseUpdateManifest } from './releases'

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
  const labels = {
    ru: 'версия 1.1.0', en: 'version 1.1.0', uk: 'версія 1.1.0',
    es: 'versión 1.1.0', de: 'Version 1.1.0', pl: 'wersja 1.1.0',
  }

  it.each(LANGS)('на языке %s видна только версия всех платформ', (lang) => {
    const windows = parseUpdateManifest({ version: '1.1.0+423' })!
    const ios = parseIosManifest({ version: '1.1.0', build: 1484 })!
    const android = parseAndroidManifest({ version: '1.1.0', build: 1484, size: 20 })!
    const template = translate(lang, 'версия {v}')
    for (const raw of [windows, ios.version, android.version]) {
      expect(versionText(raw, template)).toBe(labels[lang])
    }
    expect(splitBuildVersion(windows).build).toBe(423)
    expect(ios.build).toBe(1484)
    expect(android.build).toBe(1484)
  })

  it('подписи списка скрывают номер, но исходные ссылки и теги не меняются', () => {
    const windows = { version: '1.1.0+423', tag: 'windows-v1.1.0+423', url: '/downloads/release/windows-v1.1.0+423/Sonar.exe' }
    const ios = { version: '1.1.0', tag: 'ios-build-1484', url: '/downloads/release/ios-build-1484/Sonar.ipa' }
    const android = { version: '1.1.0', tag: 'android-build-1484', url: '/downloads/release/android-build-1484/Sonar.apk' }
    const builds = parseSiteBuilds({ windows: [windows], ios: [ios], android: [android] })!
    for (const [platform, raw] of [['windows', windows], ['ios', ios], ['android', android]] as const) {
      expect(optionLabel(builds[platform][0], 'ru', 'текущая')).toBe('1.1.0')
      expect(builds[platform][0]).toMatchObject({ url: raw.url, tag: raw.tag })
    }
  })
})
