import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { accountScopeChanged } from '../../lib/library-scope'

const api = {
  blendRate: vi.fn(async () => {}),
  blendBalance: vi.fn(async () => ({ echo: -0.5 })),
}
vi.mock('../../lib/api', () => ({ api }))

const { blendRatings, RATE_WINDOW_MS } = await import('./ratings.svelte')

const done = { from: { ref: 'sc:1' }, to: { ref: 'ym:2' }, kind: 'echo' as const }

describe('оценки переходов', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    api.blendRate.mockClear()
    api.blendBalance.mockClear()
    blendRatings.close()
  })
  afterEach(() => vi.useRealTimers())

  it('вопрос висит 60 с после перехода и сам пропадает', () => {
    blendRatings.open(done)
    vi.advanceTimersByTime(RATE_WINDOW_MS - 1)
    expect(blendRatings.ask).toBe(done)
    vi.advanceTimersByTime(1)
    expect(blendRatings.ask).toBeNull()
  })

  it('ответ пишется один раз и обновляет перевес', async () => {
    blendRatings.open(done)
    await blendRatings.rate(-1)
    await blendRatings.rate(1)
    expect(api.blendRate).toHaveBeenCalledTimes(1)
    expect(api.blendRate).toHaveBeenCalledWith('sc:1', 'ym:2', 'echo', -1)
    expect(blendRatings.answer).toBe(-1)
    expect(blendRatings.balance).toEqual({ echo: -0.5 })
  })

  it('не записалось — можно ответить ещё раз', async () => {
    api.blendRate.mockRejectedValueOnce(new Error('db'))
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    blendRatings.open(done)
    await blendRatings.rate(1)
    expect(blendRatings.answer).toBeNull()
    await blendRatings.rate(1)
    expect(api.blendRate).toHaveBeenCalledTimes(2)
    warn.mockRestore()
  })

  it('новый переход сбрасывает ответ и окно', () => {
    blendRatings.open(done)
    vi.advanceTimersByTime(RATE_WINDOW_MS - 10)
    const next = { ...done, kind: 'bass' as const }
    blendRatings.open(next)
    vi.advanceTimersByTime(20)
    expect(blendRatings.ask).toBe(next)
    expect(blendRatings.answer).toBeNull()
  })

  it('записанная оценка сообщается сводке (суточная сводка дописывает её в переход), неудачная — нет', async () => {
    const seen: [unknown, number][] = []
    blendRatings.onRated = (d, score) => seen.push([d, score])
    api.blendRate.mockRejectedValueOnce(new Error('db'))
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    blendRatings.open(done)
    await blendRatings.rate(1)
    expect(seen).toEqual([])
    await blendRatings.rate(-1)
    expect(seen).toEqual([[done, -1]])
    blendRatings.onRated = null
    warn.mockRestore()
  })

  it('без вопроса оценка не пишется', async () => {
    await blendRatings.rate(1)
    expect(api.blendRate).not.toHaveBeenCalled()
  })
})

describe('оценки при смене слушателя', () => {
  it('запоздалый баланс не подменяет ответ после повторного входа A → B → A', async () => {
    api.blendBalance.mockResolvedValueOnce({ echo: -1 }).mockResolvedValueOnce({ echo: 1 })
    const old = blendRatings.load()
    accountScopeChanged(true)
    accountScopeChanged(true)
    expect(blendRatings.balance).toEqual({})
    await old
    expect(blendRatings.balance).toEqual({})
    await blendRatings.load()
    expect(blendRatings.balance).toEqual({ echo: 1 })
  })

  it('карточка завершённого стыка прежнего владельца не открывается повторно', () => {
    const feedback = { binding: { current: () => false } }
    blendRatings.open({ ...done, feedback: feedback as never })
    expect(blendRatings.ask).toBeNull()
  })

  it('отмена старого окна не закрывает новое, прошлый ответ не уходит в сводку', async () => {
    const rated = vi.fn()
    blendRatings.onRated = rated
    try {
      blendRatings.open(done)
      const old = blendRatings.rate(1)
      accountScopeChanged(true)
      expect(blendRatings.ask).toBeNull()
      const next = { ...done, kind: 'bass' as const }
      blendRatings.open(next)
      await old
      expect(blendRatings.ask).toBe(next)
      expect(blendRatings.answer).toBeNull()
      expect(rated).not.toHaveBeenCalled()
    } finally {
      blendRatings.close()
      blendRatings.onRated = null
    }
  })
})
