import { describe, expect, it } from 'vitest'
import { queueViewport } from './queue-viewport'
import { QUEUE_WINDOW } from './queue-view'

describe('ephemeral queue reading position', () => {
  it('separates surfaces, occurrences and authenticated sessions; does not reset at natural Next', () => {
    const ids = [11, 12, 13], first = queueViewport('side', 's', ids, 'A')
    first.top = 321; first.limit = 90
    expect(queueViewport('side', 's', [...ids, 14], 'A')).toBe(first)
    expect(queueViewport('full', 's', ids, 'A')).toEqual({top: 0, limit: QUEUE_WINDOW})
    expect(queueViewport('side', 's', ids.slice(1), 'A')).toBe(first)
    expect(queueViewport('side', 's', [21, 22], 'A')).not.toBe(first)
    const next = queueViewport('side', 's', [21, 22], 'A')
    expect(queueViewport('side', 's', [21, 22], 'B')).not.toBe(next)
    const old = queueViewport('player', 'list:1', [11], 'A')
    expect(queueViewport('player', 'list:2', [11], 'A')).not.toBe(old)
  })
})
