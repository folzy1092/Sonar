import { afterEach, expect, it, vi } from 'vitest'
import { player } from './player.svelte'
import { sleep } from './sleep.svelte'
import { api } from '../lib/api'

const volume = player.volume, media = player['audio']
afterEach(() => {
  vi.restoreAllMocks()
  player['audio'] = media
  player.playing = false
  player['afterWake'] = undefined
  player.volume = volume
  sleep.endsAt = null
})

it('mute возвращает последнюю ненулевую громкость на общем выходе', () => {
  vi.spyOn(api,'setSetting').mockResolvedValue(undefined)
  player.setVolume(.09)
  player.toggleMute()
  expect(player.volume).toBe(0)
  player.toggleMute()
  expect(player.volume).toBe(.09)
})

it.each(['active','paused','intent','pause','route','timer','track','call'])('пробуждение Mac с состоянием %s', async state => {
  const deck = { paused: state === 'paused' }
  player['audio'] = deck as HTMLAudioElement
  player.playing = !deck.paused
  vi.spyOn(player['snap'], 'schedule').mockImplementation(() => {})
  vi.spyOn(player, 'pause').mockImplementation(() => { deck.paused = true; player.playing = false; player.pauseGeneration++ })
  const play = vi.spyOn(player, 'play').mockResolvedValue(undefined)
  await player['powerChanged']('sleep')
  if (state === 'intent') player.intentGeneration++
  if (state === 'pause') player.pause()
  if (state === 'route') player.output.revision++
  if (state === 'timer') sleep.endsAt = Date.now() - 100
  if (state === 'track') player['loadToken']++
  if (state === 'call') player.inCall = true
  await player['powerChanged']('wake')
  await player['powerChanged']('wake')
  expect(play).toHaveBeenCalledTimes(state === 'active' ? 1 : 0)
  player.inCall = false
})
