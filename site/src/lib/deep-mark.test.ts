import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { SONAR_DEEP_PATHS } from '../../../shared/sonar-deep-mark'

const component = (path: string) => readFileSync(new URL('../components/' + path, import.meta.url), 'utf8')

describe('Sonar Deep emblem on the site', () => {
  it('uses the same approved currentColor vector as the desktop app', () => {
    expect(SONAR_DEEP_PATHS).toHaveLength(2)
    expect(component('Icon.astro')).toContain("from '../../../shared/sonar-deep-mark'")
    expect(component('Icon.astro')).toContain('SONAR_DEEP_PATHS.map')
    expect(component('Icon.astro')).toContain('fill="currentColor"')
  })

  it('renders the mark on Deep plan badges instead of generic diamonds', () => {
    for (const path of ['home/DeepTeaser.astro', 'home/Features.astro', 'pay/PayForm.astro']) {
      expect(component(path)).toContain('name="sonar:deep"')
      expect(component(path)).not.toContain('name="mc:diamond-line"')
    }
  })
})
