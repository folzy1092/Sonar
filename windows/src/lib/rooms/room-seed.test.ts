import { describe, expect, it, vi } from 'vitest'
import type { Track } from '../api'
import { prepareSeed, sameSelection, sendSeed, shareableTrack } from './room-seed'

const track = (ref: string, available = true) => ({ ref, available, title: 'Заголовок', url: 'file:///private' }) as Track
const queue = (n: number) => ({
  tracks: Array.from({ length: n }, (_, i) => track('sc:' + i)),
  order: Array.from({ length: n }, (_, i) => n - 1 - i),
  pos: n >= 37 ? 36 : 0, entryIds: Array.from({ length: n }, (_, i) => i + 1),
  positionMs: 31_000, playing: true, context: 'personal',
})

describe('перенос очереди в комнату', () => {
  it.each([0, 1, 255, 1000])('сохраняет порядок, дубли и позицию для %d строк', async n => {
    const source = queue(n)
    if (n > 36) source.tracks[source.order[36]] = source.tracks[source.order[3]]
    const seed = prepareSeed(source, n ? 'all' : 'empty')
    const refs: unknown[] = []
    const post = vi.fn(async (path: string, body: Record<string, unknown>) => {
      expect(JSON.stringify(body)).not.toMatch(/private|Заголовок|occurrences/)
      if (path === 'rooms/queue/part') {
        refs.push(...body.refs as string[])
        return { part: body.part, total: n }
      }
      return { id: 'room' }
    })
    await sendSeed(seed, ['mira'], post, () => true)
    expect(refs).toEqual(source.order.map(i => source.tracks[i].ref))
    expect(post).toHaveBeenCalledTimes(1 + Math.ceil(n / 100))
    expect(post).toHaveBeenLastCalledWith('rooms/queue/create', {
      request_id: seed.requestId, total: n, invite: ['mira'], pos: source.pos,
      playing: !!n, position_ms: n ? 31_000 : 0,
    })
  })

  it('пропуски до текущего дубля смещают индекс, а недоступный текущий означает паузу с нуля', () => {
    const source = queue(4)
    source.pos = 2
    source.tracks = [track('ym:8'), track('sc:5'), track('local:42'), track('sc:5')]
    expect(prepareSeed(source)).toMatchObject({ pos: 1, skipped: 1, positionMs: 31_000, playing: true })
    expect(prepareSeed(source, 'current')).toMatchObject({ pos: 0, skipped: 0, tracks: [track('sc:5')] })
    source.tracks[1] = track('sc:5', false)
    expect(prepareSeed(source)).toMatchObject({ pos: 0, skipped: 2, currentAvailable: false, playing: false, positionMs: 0 })
    expect(prepareSeed(source, 'current').tracks).toEqual([])
  })

  it('изменение позиции в треке допустимо, выбор другого дубля или перестановка требуют нового подтверждения', () => {
    const source = queue(2)
    source.tracks[1] = source.tracks[0]
    const preview = prepareSeed(source)
    expect(sameSelection(preview, prepareSeed({ ...source, positionMs: 32_000 }))).toBe(true)
    expect(sameSelection(preview, prepareSeed({ ...source, pos: 1 }))).toBe(false)
    expect(sameSelection(preview, prepareSeed({ ...source, order: [0, 1] }))).toBe(false)
  })

  it.each(['local:1', 'sc:1?token=x', 'file:///audio', 'sc:../file', 'yt:', 'ym:1\n', 'sp:12/34'])('не передаёт %s', ref => {
    expect(shareableTrack(track(ref))).toBeNull()
  })

  it('не обрезает сверх предела и не создаёт пустую комнату при отсутствии доступных строк', async () => {
    const post = vi.fn()
    for (const source of [queue(1001), queue(0), { ...queue(3), context: 'room:another' }]) {
      await expect(sendSeed(prepareSeed(source), [], post, () => true)).rejects.toThrow('bad_queue')
    }
    expect(post).not.toHaveBeenCalled()
  })

  it('при смене сеанса во время передачи нет следующей части и публикации', async () => {
    let active = true
    const post = vi.fn(async () => { active = false; return { part: 0, total: 255 } })
    await expect(sendSeed(prepareSeed(queue(255)), [], post, () => active)).resolves.toBeNull()
    expect(post).toHaveBeenCalledTimes(1)
  })

  it('отсутствие подтверждения или обрыв исключают публикацию, при повторе остаётся тот же ключ', async () => {
    const seed = prepareSeed(queue(255))
    const post = vi.fn().mockResolvedValueOnce(null).mockRejectedValueOnce(new Error('network'))
    await expect(sendSeed(seed, [], post, () => true)).rejects.toThrow('queue_incomplete')
    await expect(sendSeed(seed, [], post, () => true)).rejects.toThrow('network')
    expect(post.mock.calls[0]).toEqual(post.mock.calls[1])
    expect(post).toHaveBeenCalledTimes(2)
  })
})
