import { describe, expect, test } from 'vitest'
import fixture from './playlist-copy.fixture.json'
import { copyName, freeName, queueName, queueOrigin, queueTracks } from './playlist-copy'

describe('playlist-copy — общий пример с iPhone', () => {
  test('имя копии', () => {
    for (const c of fixture.copyName) expect(copyName(c.name, c.taken, 'копия', c.max ?? 200)).toBe(c.out)
  })
  test('свободное имя очереди', () => {
    for (const c of fixture.freeName) expect(freeName(c.name, c.taken)).toBe(c.out)
  })
  test('что сохранить из очереди', () => {
    for (const c of fixture.queueTracks) {
      const tracks = c.refs.map((ref) => ({ ref }))
      expect(queueTracks(tracks, c.order, c.max).map((t) => t.ref)).toEqual(c.out)
    }
  })
})

describe('имя очереди', () => {
  test('откуда очередь', () => {
    expect(queueOrigin('wave', 'Sonar Mix по «X»')).toEqual({ kind: 'wave' })
    expect(queueOrigin('mix:similar', 'Похоже на «Зомби»')).toEqual({ kind: 'mix', title: 'Похоже на «Зомби»' })
    expect(queueOrigin('mix:x', '  ')).toEqual({ kind: 'queue' })
    expect(queueOrigin('pl_1', 'Ночь')).toEqual({ kind: 'queue' })
    expect(queueOrigin(null, null)).toEqual({ kind: 'queue' })
  })
  test('день и короткий месяц без точки', () => {
    const d = new Date(2026, 11, 1)
    expect(queueName('Sonar Mix', d, 'ru')).toBe('Sonar Mix · 1 дек')
    expect(queueName('Queue', d, 'en')).toBe('Queue · Dec 1')
  })
})
