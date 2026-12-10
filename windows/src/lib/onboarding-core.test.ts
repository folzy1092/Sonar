import { describe, expect, it } from 'vitest'
import fixture from './onboarding.fixture.json'
import {
  ONBOARDING_DONE_KEY,
  ONBOARDING_TIPS,
  ONBOARDING_TIPS_KEY,
  TIP_IDS,
  canContinueFromService,
  markSeen,
  nextTip,
  parseSeenTips,
  skipAll,
  startStep,
  type StartInput,
  type StartStep,
  type TipId,
} from './onboarding-core'

describe('ключи и список подсказок', () => {
  it('ключи и порядок совпадают с общей фикстурой', () => {
    expect(ONBOARDING_DONE_KEY).toBe(fixture.keys.done)
    expect(ONBOARDING_TIPS_KEY).toBe(fixture.keys.tips)
    expect([...TIP_IDS]).toEqual(fixture.tipOrder)
  })

  it('подсказок не больше шести, у каждой есть заголовок и текст', () => {
    expect(ONBOARDING_TIPS.length).toBeLessThanOrEqual(6)
    for (const tip of ONBOARDING_TIPS) {
      expect(tip.title.trim()).not.toBe('')
      expect(tip.text.trim()).not.toBe('')
    }
  })
})

describe('startStep', () => {
  for (const row of fixture.startStep) {
    it(row.name, () => {
      expect(startStep(row.input as StartInput)).toBe(row.expect as StartStep)
    })
  }

  it('кейсов в фикстуре не меньше десяти', () => {
    expect(fixture.startStep.length).toBeGreaterThanOrEqual(10)
  })
})

describe('canContinueFromService', () => {
  for (const row of fixture.canContinueFromService) {
    it(row.name, () => {
      expect(canContinueFromService(row.connected)).toBe(row.expect)
    })
  }

  it('нужен хотя бы один сервис', () => {
    expect(canContinueFromService(0)).toBe(false)
    expect(canContinueFromService(-1)).toBe(false)
    expect(canContinueFromService(1)).toBe(true)
    expect(canContinueFromService(4)).toBe(true)
  })
})

describe('nextTip', () => {
  for (const row of fixture.nextTip) {
    it(row.name, () => {
      const visible = new Set<string>(row.visible)
      expect(nextTip(row.seen, (id: TipId) => visible.has(id))).toBe(row.expect)
    })
  }
})

describe('markSeen и skipAll', () => {
  for (const row of fixture.markSeen) {
    it(row.name, () => {
      expect(markSeen(row.seen, row.id)).toEqual(row.expect)
    })
  }

  it('добавляет id и не мутирует исходный список', () => {
    const seen = ['search']
    const next = markSeen(seen, 'mix')
    expect(next).toEqual(['search', 'mix'])
    expect(seen).toEqual(['search'])
  })

  it('повторный id не дублируется, но возвращается новый массив', () => {
    const seen = ['search']
    const next = markSeen(seen, 'search')
    expect(next).toEqual(['search'])
    expect(next).not.toBe(seen)
  })

  it('skipAll ставит «пройдено»', () => {
    expect(skipAll()).toBe(true)
  })
})

describe('parseSeenTips', () => {
  for (const row of fixture.parseTips) {
    it(row.name, () => {
      expect(parseSeenTips(row.raw)).toEqual(row.expect)
    })
  }
})
