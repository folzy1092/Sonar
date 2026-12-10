// Подсказки первого запуска: тексты приходят из ядра (`ONBOARDING_TIPS`) переменной, а не литералом в `t('…')`, поэтому
// сторож покрытия переводов (i18n-coverage.test.ts) их не видит. Здесь проверяем их отдельно, на все пять языков.
import { describe, expect, it } from 'vitest'
import { ONBOARDING_TIPS } from './onboarding-core'
import tips from '../app/onboarding/Tips.svelte?raw'
import about from '../pages/settings/About.svelte?raw'

type Dict = Record<string, string>
const merged = (mods: Record<string, unknown>): Dict => Object.assign({}, ...Object.values(mods).map((m) => (m as { default: Dict }).default))
const dicts: Record<string, Dict> = {
  en: merged(import.meta.glob('../i18n/en/*.ts', { eager: true })),
  uk: merged(import.meta.glob('../i18n/uk/*.ts', { eager: true })),
  es: merged(import.meta.glob('../i18n/es/*.ts', { eager: true })),
  de: merged(import.meta.glob('../i18n/de/*.ts', { eager: true })),
  pl: merged(import.meta.glob('../i18n/pl/*.ts', { eager: true })),
}

const literals = (src: string) => [...src.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)].map((m) => m[1])
const keys = [
  ...ONBOARDING_TIPS.flatMap((x) => [x.title, x.text]),
  ...literals(tips),
  ...literals(about).filter((k) => /[Пп]одсказк|Коротко покажу/.test(k)),
]

describe('переводы подсказок первого запуска', () => {
  it('сканер нашёл строки слоя подсказок', () => {
    expect(keys).toContain('Пропустить')
    expect(keys).toContain('Показать подсказки снова')
  })

  for (const [lang, dict] of Object.entries(dicts)) {
    it(`каждая строка переведена: ${lang}`, () => {
      const missing = [...new Set(keys)].filter((k) => !(k in dict) || dict[k] === '')
      expect(missing).toEqual([])
    })
  }

  it('«{n} из {total}» не теряет подстановки ни в одном языке', () => {
    for (const [lang, dict] of Object.entries(dicts)) {
      expect(dict['{n} из {total}'], lang).toMatch(/\{n\}.*\{total\}/)
    }
  })
})
