import { afterEach, expect, it, vi } from 'vitest'
import { player } from './player.svelte'
import { sleep } from './sleep.svelte'
import { api } from '../lib/api'

const volume = player.volume, media = player['audio']
afterEach(() => {
  vi.restoreAllMocks()
  player['audio'] = media
  player.playing = false
  player.inCall = false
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

it.each(['active','paused','intent','pause','route','timer','track','call','latePlay','latePause','lateManual','resumed'])('пробуждение Mac с состоянием %s', async state => {
  const deck = { paused: state === 'paused' }
  player['audio'] = deck as HTMLAudioElement
  player.playing = !deck.paused && state !== 'latePlay'
  vi.spyOn(player['snap'], 'schedule').mockImplementation(() => {})
  vi.spyOn(player, 'pause').mockImplementation(() => {
    deck.paused = true
    // В WebKit свойство paused уже изменилось, но событие может прийти после wake.
    if (state !== 'latePause' && state !== 'lateManual') player.playing = false
    player.pauseGeneration++
  })
  const play = vi.spyOn(player, 'play').mockResolvedValue(undefined)
  await player['powerChanged']('sleep')
  if (state === 'intent') player.intentGeneration++
  if (state === 'pause' || state === 'lateManual') player.pause()
  if (state === 'resumed') deck.paused = false
  if (state === 'route') player.output.revision++
  if (state === 'timer') sleep.endsAt = Date.now() - 100
  if (state === 'track') player['loadToken']++
  if (state === 'call') player.inCall = true
  await player['powerChanged']('wake')
  await player['powerChanged']('wake')
  const active = ['active', 'latePlay', 'latePause'].includes(state)
  expect(play).toHaveBeenCalledTimes(active ? 1 : 0)
  if (active) expect(play).toHaveBeenCalledWith(false)
})
