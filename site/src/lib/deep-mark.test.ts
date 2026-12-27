import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { SONAR_DEEP_PATHS } from '../../../shared/sonar-deep-mark'

const component = (path: string) => readFileSync(new URL('../components/' + path, import.meta.url), 'utf8')

describe('Эмблема Sonar Deep на сайте', () => {
  it('используется общий с плеером ПК вектор с цветом текста', () => {
    expect(SONAR_DEEP_PATHS).toHaveLength(2)
    expect(component('Icon.astro')).toContain("from '../../../shared/sonar-deep-mark'")
    expect(component('Icon.astro')).toContain('SONAR_DEEP_PATHS.map')
    expect(component('Icon.astro')).toContain('fill="currentColor"')
  })

  it('помечает эмблемой условия Deep на странице оплаты и на главной', () => {
    for (const path of ['home/DeepTeaser.astro', 'home/FeaturePreview.astro', 'pay/PayForm.astro']) {
      expect(component(path)).toContain('name="sonar:deep"')
      expect(component(path)).not.toContain('name="mc:diamond-line"')
    }
  })
})
