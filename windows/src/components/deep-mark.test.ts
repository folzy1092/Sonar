import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { icons } from './icons'
import { SONAR_DEEP_PATHS } from '../../../shared/sonar-deep-mark'

const source = (relative: string) => readFileSync(new URL(relative, import.meta.url), 'utf8')

describe('Sonar Deep emblem', () => {
  it('uses the single approved two-silhouette vector independent of icon style', () => {
    expect(icons.deep).toBe(SONAR_DEEP_PATHS)
    expect(SONAR_DEEP_PATHS).toHaveLength(2)
    for (const path of SONAR_DEEP_PATHS) expect(path).toMatch(/^M.*Z$/)
    expect(source('./Icon.svelte')).toContain("{#if name === 'deep'}")
    expect(source('./Icon.svelte')).toContain('fill="currentColor"')
  })

  it('replaces only the subscription marks, not the waveform icon', () => {
    expect(source('../pages/settings-section.svelte.ts')).toContain("title: 'Sonar Deep', icon: 'deep'")
    for (const file of ['DeepStatus', 'Subscription']) {
      const component = source('../pages/settings/' + file + '.svelte')
      expect(component).toContain('name="deep"')
      expect(component).not.toContain('name="waveform"')
    }
    expect(source('../app/Rail.svelte')).toContain('name="waveform"')
  })
})
