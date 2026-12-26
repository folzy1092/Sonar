import { expect, it } from 'vitest'
import { render } from 'svelte/server'
import Switch from '../components/settings/Switch.svelte'
import speed from './SpeedButton.svelte?raw'

it('у аудиоэффектов подпись остаётся текстом, маркер рисует общий каталог', () => {
  expect(speed).not.toContain('✦')
  expect(speed.match(/title=\{t\('(?:Реверберация|Пространство)'\)\}\s+marker="sparkles"/g)).toHaveLength(2)
  const props = { title: 'Эффект', on: true }
  expect(render(Switch, { props }).body).not.toContain('<svg')
  const marked = render(Switch, { props: { ...props, marker: 'sparkles' } }).body
  expect(marked).toContain('Эффект')
  expect(marked).toMatch(/<svg[^>]+i-sparkles[^>]+aria-hidden="true"/)
  expect(marked).toContain('aria-checked="true"')
})
