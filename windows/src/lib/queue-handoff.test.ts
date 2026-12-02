import { describe, expect, it } from 'vitest'
import { assemble, handoffPlan, missingRefs, HANDOFF_MAX } from './queue-handoff'

const card = (ref: string, title = ref) => ({ ref, title })

describe('handoffPlan', () => {
  it('takes the queue window and counts what did not fit', () => {
    expect(handoffPlan({ ref: 'sc:2', queue: ['sc:1', 'sc:2', 'sc:3'], queue_index: 1, queue_total: 340 })).toEqual({
      refs: ['sc:1', 'sc:2', 'sc:3'],
      index: 1,
      more: 337,
    })
  })

  it('old clients without queue_total — nothing more', () => {
    expect(handoffPlan({ ref: 'sc:1', queue: ['sc:1', 'sc:2'], queue_index: 0 }).more).toBe(0)
  })

  it('falls back to the current track when the window is broken', () => {
    const one = { refs: ['sc:9'], index: 0, more: 0 }
    expect(handoffPlan({ ref: 'sc:9' })).toEqual(one)
    expect(handoffPlan({ ref: 'sc:9', queue: ['sc:1', 'sc:2'], queue_index: 1, queue_total: 50 })).toEqual(one)
    expect(handoffPlan({ ref: 'sc:9', queue: ['sc:9'], queue_index: 3 })).toEqual(one)
    expect(handoffPlan({ ref: 'sc:9', queue: ['sc:9', 5], queue_index: 0 })).toEqual(one)
    expect(handoffPlan({ ref: 'sc:9', queue: 'sc:9', queue_index: 0 })).toEqual(one)
  })

  it('never takes more than the server window', () => {
    const queue = Array.from({ length: 500 }, (_, i) => `sc:${i}`)
    const plan = handoffPlan({ ref: 'sc:0', queue, queue_index: 0, queue_total: 500 })
    expect(plan.refs).toHaveLength(HANDOFF_MAX)
    expect(plan.more).toBe(300)
  })
})

describe('missingRefs', () => {
  it('asks only untitled refs the services can fill, once', () => {
    const cards = new Map([
      ['sc:1', card('sc:1')],
      ['sc:2', { ref: 'sc:2', title: '' }],
    ])
    const plan = { refs: ['sc:1', 'sc:2', 'ym:3', 'local:x', 'sc:2'], index: 0, more: 0 }
    expect(missingRefs(plan, cards)).toEqual(['sc:2', 'ym:3'])
  })

  it('starts from the current track, the past goes last', () => {
    const plan = { refs: ['sc:1', 'sc:2', 'sc:3', 'sc:4'], index: 2, more: 0 }
    expect(missingRefs(plan, new Map())).toEqual(['sc:3', 'sc:4', 'sc:1', 'sc:2'])
  })
})

describe('assemble', () => {
  it('keeps order, drops untitled refs and recomputes the index', () => {
    const plan = { refs: ['sc:1', 'sc:2', 'sc:3', 'sc:4'], index: 2, more: 0 }
    const cards = new Map([
      ['sc:1', card('sc:1')],
      ['sc:3', card('sc:3', 'cached')],
      ['sc:4', card('sc:4')],
    ])
    const got = assemble(plan, cards, card('sc:3', 'from state'))
    expect(got.tracks.map((t) => t.title)).toEqual(['sc:1', 'cached', 'sc:4'])
    expect(got.index).toBe(1)
  })

  it('the current track stays even without a card', () => {
    const plan = { refs: ['sc:1', 'sc:2'], index: 1, more: 0 }
    const got = assemble(plan, new Map(), card('sc:2', 'from state'))
    expect(got).toEqual({ tracks: [card('sc:2', 'from state')], index: 0 })
  })
})
