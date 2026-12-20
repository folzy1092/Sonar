import { expect, it, vi } from 'vitest'

vi.mock('../i18n.svelte', () => ({ lang: () => locale }))
let locale = 'ru'
const { windowsClipText } = await import('./windows-copy')

it('switches the Windows clip action with the interface language', () => {
  const cases = {
    ru: 'Включить в плеере',
    en: 'Play in Sonar',
    uk: 'Увімкнути в плеєрі',
    es: 'Reproducir en Sonar',
    de: 'In Sonar abspielen',
    pl: 'Odtwórz w Sonar',
  }
  for (const [language, label] of Object.entries(cases)) {
    locale = language
    expect(windowsClipText('Включить в плеере')).toBe(label)
  }
})
