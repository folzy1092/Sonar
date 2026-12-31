// Место в Sonar Deep отдаётся только другу: вместо поля «@username» — список друзей без подписки.
// Компоненты в тестах не монтируем: логика выбора подписи — юнит, сам экран — сторож по исходнику.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import { candidatesOf, seatsEmpty, subscriptionTimeline } from './deep-seats'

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

describe('отдельный срок текущего тарифа и всей подписки', () => {
  it('Echo30 затем Ping12, без догадки по старому серверу', () => {
    const now = 1800000000000, day = 86400000
    const state = { deep: true, plan: 'echo', via: 'own', ends_at: now + 42 * day,
      plan_ends_at: now + 30 * day, subscription_ends_at: now + 42 * day,
      next_plan: 'ping', next_plan_starts_at: now + 30 * day }
    expect(subscriptionTimeline(state)).toEqual({ planEnd: now + 30 * day,
      totalEnd: now + 42 * day, nextPlan: 'ping', nextStart: now + 30 * day })
    expect(subscriptionTimeline({ deep: true, plan: 'echo', ends_at: state.ends_at }))
      .toEqual({ planEnd: null, totalEnd: state.ends_at, nextPlan: null, nextStart: null })
    expect(subscriptionTimeline({ ...state, subscription_ends_at: state.plan_ends_at }).nextPlan).toBeNull()
    expect(subscriptionTimeline({ ...state, plan_ends_at: state.ends_at + day }).planEnd).toBeNull()
    expect(subscriptionTimeline({ ...state, next_plan_starts_at: now + 31 * day }).nextPlan).toBeNull()
    expect(subscriptionTimeline({ ...state, via: null }).nextPlan).toBeNull()
    expect(subscriptionTimeline({ ...state, via: 'seat' }))
      .toEqual({ planEnd: state.plan_ends_at, totalEnd: state.plan_ends_at, nextPlan: null, nextStart: null })
    expect(subscriptionTimeline({ deep: true, via: 'seat', ends_at: state.ends_at }).totalEnd).toBeNull()
    expect(subscriptionTimeline({ ...state, deep: false }).totalEnd).toBeNull()
  })

  it('карточка показывает текущий тариф, следующий период и общий срок отдельно', () => {
    expect(src).toContain('subscriptionTimeline(info)')
    expect(src).toContain('Текущий тариф до {date}')
    expect(src).toContain('Затем {plan} с {date}')
    expect(src).toContain('Общий срок подписки до {date}')
  })
})
