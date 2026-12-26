import { afterEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import type { DeckChain } from './blend/deck-chain'
import { player } from './player.svelte'

function setup() {
  const media = Object.assign(new EventTarget(), {
    currentTime: 75, duration: 80, playbackRate: 1, src: 'test', ended: false, paused: false, seeking: false,
  })
  const deck = media as unknown as HTMLAudioElement
  player.tracks = [0, 1].map(() => ({ ref: 'sc:1', title: 'A', duration_ms: 80_000 } as Track))
  player.order = [0, 1]
  player.pos = 0
  player.context = 'queue'
  player.entryIds = [51, 52]
  player['audio'] = deck
  player['rateSource'] = { el: deck, ref: 'sc:1' }
  player['ctx'] = {} as AudioContext
  player['chains'].set(deck, {} as DeckChain)
  player.loading = false
  player.playing = true
  player.durationMs = 80_000
  const play = vi.spyOn(player, 'play').mockResolvedValue()
  const next = vi.spyOn(player, 'next').mockResolvedValue()
  const blend = vi.spyOn(player.blend, 'consider').mockReturnValue(false)
  const cancel = vi.spyOn(player.blend, 'cancel')
  const stream = vi.spyOn(api, 'streamUrl').mockRejectedValue(new Error('offline'))
  vi.spyOn(player as unknown as { updateMedia(): void }, 'updateMedia').mockImplementation(() => {})
  return { media, play, next, blend, cancel, stream }
}

afterEach(() => {
  player.stopLyricLoop()
  player.playing = false
  player['audio'] = null
  player['rateSource'] = null
  player['chains'].clear()
  player['ctx'] = null
  player.mediaPlayingHook = null
  vi.restoreAllMocks()
})

it.each([0.7, 1, 1.3])('при %s× играет выбранный фрагмент, не запускает сведение на его границе', rate => {
  const { media, blend, stream, cancel } = setup()
  media.playbackRate = rate
  expect(player.startLyricLoop(75_300, 79_900)).toBe(true)
  expect(cancel).toHaveBeenCalledOnce()
  expect(media.currentTime).toBe(75.3)
  media.currentTime = 79.89
  player['onTime']()
  expect(media.currentTime).toBe(79.89)
  media.currentTime = 79.91
  player['onTime']()
  expect(media.currentTime).toBe(75.3)
  expect(player.positionMs).toBe(75_300)
  expect(blend).not.toHaveBeenCalled()
  expect(stream).not.toHaveBeenCalled()
  player.stopLyricLoop()
  player['onTime']()
  expect(blend).toHaveBeenCalledOnce()
})

it('конец последнего фрагмента остаётся на этом треке', () => {
  const { media, play, next } = setup()
  player.startLyricLoop(78_000, 80_000)
  media.ended = media.paused = true
  media.currentTime = 80
  player['onEnded']()
  expect(media.currentTime).toBe(78)
  expect(next).not.toHaveBeenCalled()
  expect(play).toHaveBeenCalledExactlyOnceWith(false)
})

it('пауза и перемотка внутри сохраняют цикл, перемотка за пределы снимает', () => {
  const { media } = setup()
  player.startLyricLoop(40_000, 47_000)
  media.paused = true
  media.currentTime = 47
  player['onTime']()
  expect(media.currentTime).toBe(47)
  player.seek(44_000)
  expect(player.lyricLoop).toBeTruthy()
  player.seek(47_000)
  expect(player.lyricLoop).toBeNull()
})

it('следующее вхождение того же ref не наследует фрагмент', () => {
  const { media } = setup()
  player.startLyricLoop(40_000, 47_000)
  player.pos = 1
  media.currentTime = 48
  player['onTime']()
  expect(media.currentTime).toBe(48)
  expect(player.lyricLoop).toBeNull()
})

it('не начинает повтор в комнате, клипе, при загрузке или ошибочном диапазоне', () => {
  const { media } = setup()
  expect(player.startLyricLoop(-1, 2_000)).toBe(false)
  expect(player.startLyricLoop(1_000, 90_000)).toBe(false)
  expect(player.startLyricLoop(10_000, 10_000)).toBe(false)
  player.context = 'room:1'
  expect(player.startLyricLoop(1_000, 2_000)).toBe(false)
  player.context = 'queue'
  player.mediaPlayingHook = () => false
  expect(player.startLyricLoop(1_000, 2_000)).toBe(false)
  player.mediaPlayingHook = null
  player.loading = true
  expect(player.startLyricLoop(1_000, 2_000)).toBe(false)
  expect(media.currentTime).toBe(75)
})

it('преждевременный конец отрывка не отправляет плеер в бесконечный повтор', () => {
  const { media, play } = setup()
  player.startLyricLoop(40_000, 47_000)
  media.currentTime = 20
  media.ended = true
  expect(player['repeatLyrics']()).toBe(false)
  expect(player.lyricLoop).toBeNull()
  expect(play).not.toHaveBeenCalled()
})
