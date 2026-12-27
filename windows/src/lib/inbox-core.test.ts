import { describe, expect, it } from 'vitest'
import { INBOX_KEEP_MS, REACT_GAP_MS, canReact, cardTrack, eventSections, cursor, mergeItems, newReactions, pending, recent, trackCard, type InboxItem } from './inbox-core'

const NOW = 1_800_000_000_000
const card = { ref: 'ym:1', title: 'Трек', artist: 'Артист', cover_url: null, duration_ms: 1000 }

function item(over: Partial<InboxItem>): InboxItem {
  return {
    id: 'i_1',
    kind: 'suggestion',
    from: { username: 'kostya', display_name: 'Костя' },
    track: card,
    emoji: null,
    answer: null,
    created_at: NOW - 1000,
    updated_at: NOW - 1000,
    ...over,
  }
}

describe('inbox-core', () => {
  it('разделяет события, хранит удалённый объект и не повторяет прочитанную реакцию', () => {
    const reaction = item({ id: 'r', kind: 'reaction', track: null, read_at: NOW })
    const suggestion = item({ id: 's', read_at: NOW })
    const rows = [suggestion, reaction, item({ created_at: NOW - INBOX_KEEP_MS })]
    expect(eventSections(rows, NOW).map(group => group.rows)).toEqual([[reaction], [suggestion]])
    expect(newReactions([], [reaction])).toEqual([])
    expect(pending(rows, NOW)).toEqual([suggestion])
  })
  it('mergeItems: свежая версия побеждает, старая — нет; новые сверху', () => {
    const old = [item({ id: 'a', answer: 'next', updated_at: NOW }), item({ id: 'b', created_at: NOW - 5000 })]
    const fresh = [item({ id: 'a', answer: null, updated_at: NOW - 10 }), item({ id: 'c', created_at: NOW })]
    const out = mergeItems(old, fresh)
    expect(out.map((i) => i.id)).toEqual(['c', 'a', 'b'])
    expect(out.find((i) => i.id === 'a')?.answer).toBe('next')
  })

  it('newReactions — только реакции, которых ещё не было', () => {
    const old = [item({ id: 'a', kind: 'reaction', emoji: '🔥' })]
    const fresh = [item({ id: 'a', kind: 'reaction', emoji: '🔥' }), item({ id: 'b', kind: 'reaction', emoji: '👀' }), item({ id: 'c' })]
    expect(newReactions(old, fresh).map((i) => i.id)).toEqual(['b'])
  })

  it('cursor — наибольший updated_at, пусто — 0', () => {
    expect(cursor([])).toBe(0)
    expect(cursor([item({ updated_at: 5 }), item({ updated_at: 9 })])).toBe(9)
  })

  it('recent отбрасывает старше 7 дней и без трека', () => {
    const list = [item({ id: 'old', created_at: NOW - INBOX_KEEP_MS }), item({ id: 'none', track: null }), item({ id: 'ok' })]
    expect(recent(list, NOW).map((i) => i.id)).toEqual(['ok'])
  })

  it('pending — только предложения без ответа, старые первыми', () => {
    const list = [
      item({ id: 'new', created_at: NOW - 10 }),
      item({ id: 'first', created_at: NOW - 100 }),
      item({ id: 'done', answer: 'queue' }),
      item({ id: 'react', kind: 'reaction', emoji: '🔥' }),
    ]
    expect(pending(list, NOW).map((i) => i.id)).toEqual(['first', 'new'])
  })

  it('canReact — не чаще раза в 30 с', () => {
    expect(canReact(undefined, NOW)).toBe(true)
    expect(canReact(NOW - REACT_GAP_MS + 1, NOW)).toBe(false)
    expect(canReact(NOW - REACT_GAP_MS, NOW)).toBe(true)
  })

  it('карточка ⇄ трек без потерь', () => {
    expect(trackCard(cardTrack(card))).toEqual(card)
    expect(cardTrack({ ...card, duration_ms: undefined }).duration_ms).toBe(0)
  })
})
