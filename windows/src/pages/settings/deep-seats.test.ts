// Место в Sonar Deep отдаётся только другу: вместо поля «@username» — список друзей без подписки.
// Компоненты в тестах не монтируем: логика выбора подписи — юнит, сам экран — сторож по исходнику.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import { candidatesOf, seatsEmpty } from './deep-seats'

const src = readFileSync(fileURLToPath(new URL('./DeepStatus.svelte', import.meta.url)), 'utf8')

describe('кандидаты на место', () => {
  it('берутся из ответа сервера, у старого сервера — пусто', () => {
    const a = { username: 'anna', display_name: 'Анна', avatar_url: null }
    expect(candidatesOf({ candidates: [a] })).toEqual([a])
    expect(candidatesOf({})).toEqual([])
    expect(candidatesOf({ candidates: null })).toEqual([])
    expect(candidatesOf(null)).toEqual([])
  })

  it('пустая подпись: нет друзей, все с Deep, друзья ещё не загрузились', () => {
    expect(seatsEmpty(0)).toBe('no_friends')
    expect(seatsEmpty(3)).toBe('all_deep')
    expect(seatsEmpty(null)).toBe('unknown')
  })
})

describe('экран мест', () => {
  it('на каждого кандидата кнопка, клик шлёт POST с его ником', () => {
    expect(src).toMatch(/\{#each candidates as c \(c\.username\)\}/)
    expect(src).toContain('onclick={() => give(c)}')
    expect(src).toMatch(/serverApi<SubState>\('POST', 'me\/subscription\/seats', \{ username: m\.username \}\)/)
  })

  it('поля с ником больше нет', () => {
    expect(src).not.toContain('placeholder="@username"')
    expect(src).not.toContain('bind:value')
  })

  it('ошибку not_friends показывает общий act через errorText', () => {
    expect(src).toContain('const current = () => owner === scope && request === sequence')
    expect(src).toMatch(/catch \(e\) \{\s*if \(current\(\)\) toast\.show\(errorText\(e\)\)/)
  })
})
