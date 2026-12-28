import { player } from './player.svelte'
import { api } from '../lib/api'
import Hls from 'hls.js'
import { mountStream } from './mount-stream'
import { describe, expect, it, vi } from 'vitest'
import { applyOutputVolume, connectVolume, setCallGain } from './output-volume'

function graph(platform: string) {
  const gain = { value: 1, cancelScheduledValues: vi.fn(), setValueAtTime: vi.fn(), linearRampToValueAtTime: vi.fn() }
  const context = { currentTime: 2, state: 'running', createGain: () => node }
  const node = { gain, context, connect: vi.fn() }
  const source = { context, connect: vi.fn() }
  const destination = {} as AudioNode
  const decks = [{ volume: 1 }, { volume: 1 }] as HTMLAudioElement[]
  const master = connectVolume(source as unknown as AudioNode, destination, platform)
  return { gain, context, node, source, destination, decks, master }
}

describe('Громкость после сведения', () => {
  it.each(['MacIntel', 'MacArm64'])('на %s не оставляет прямого выхода и не ослабляет деки дважды', platform => {
    const { gain, source, node, destination, decks, master } = graph(platform)
    expect(source.connect.mock.calls).toEqual([[node]])
    expect(node.connect.mock.calls).toEqual([[destination]])
    expect(gain.value).toBe(0)
    for (const volume of [1, 0.5, 0, 0.8]) {
      applyOutputVolume(master, decks, volume ** 2)
      expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(volume ** 2, 2.008)
    }
    expect(decks.map(d => d.volume)).toEqual([1, 1])
  })

  it('применяет уровень до запуска и отменяет предыдущий переход при перетаскивании', () => {
    const { gain, context, decks, master } = graph('MacIntel')
    context.state = 'suspended'
    applyOutputVolume(master, decks, 0.25)
    expect(gain.setValueAtTime).toHaveBeenCalledWith(0.25, 2)
    expect(gain.linearRampToValueAtTime).not.toHaveBeenCalled()
    context.state = 'running'
    gain.value = 0.15
    context.currentTime = 3
    applyOutputVolume(master, decks, 0)
    expect(gain.cancelScheduledValues).toHaveBeenLastCalledWith(3)
    expect(gain.setValueAtTime).toHaveBeenLastCalledWith(0.15, 3)
    expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0, 3.008)
  })

  it('сохраняет управление обеими деками в Windows и без Web Audio', () => {
    const { source, destination, decks, master } = graph('Win32')
    expect(master).toBeNull()
    expect(source.connect.mock.calls).toEqual([[destination]])
    applyOutputVolume(master, decks, 0.25)
    expect(decks.map(d => d.volume)).toEqual([0.25, 0.25])
  })
})

const stream = { kind: 'hls', url: 'http://127.0.0.1/hls', quality: 'AAC', source: null, via: null } as const
const file = { ...stream, kind: 'file', url: 'http://127.0.0.1/file' } as const

it.each(['MacIntel', 'MacArm64', 'Win32'])('ползунок до старта HLS, две деки и возврат к файлу на %s', async platform => {
  const { decks, master, gain } = graph(platform)
  const native = vi.spyOn(Hls, 'isSupported').mockReturnValue(false)
  try {
    applyOutputVolume(master, decks, 0.22 ** 2)
    await mountStream(decks[0], stream, 3, false)
    expect(decks[0].currentTime).toBe(3)
    expect(decks.map(d => d.volume)).toEqual([0.22 ** 2, master ? 1 : 0.22 ** 2])
    applyOutputVolume(master, decks, 0)
    await mountStream(decks[1], stream, 0, false)
    expect(decks.map(d => d.volume)).toEqual([0, 0])
    applyOutputVolume(master, decks, 0.25)
    expect(decks.map(d => d.volume)).toEqual([0.25, 0.25])
    await mountStream(decks[0], file, 0, false)
    expect(decks.map(d => d.volume)).toEqual([master ? 1 : 0.25, 0.25])
    if (master) {
      applyOutputVolume(master, decks, 0.25, 0.2)
      expect(decks.map(d => d.volume)).toEqual([1, 0.05])
      expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0.25, 2.008)
    }
  } finally {
    native.mockRestore()
  }
})

it('SoundCloud через hls.js получает громкость до attachMedia, реагирует на mute и таймер сна', async () => {
  const { decks, master } = graph('MacIntel')
  const saved = vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
  const supported = vi.spyOn(Hls, 'isSupported').mockReturnValue(true)
  const load = vi.spyOn(Hls.prototype, 'loadSource').mockImplementation(() => {})
  const levels: number[] = []
  const attach = vi.spyOn(Hls.prototype, 'attachMedia').mockImplementation(el => {
    levels.push((el as HTMLAudioElement).volume)
  })
  const original = { volume: player.volume, before: player['beforeMute'], decks: player['decks'], master: player['masterVolume'] }
  let hls: Hls | null = null
  try {
    player['decks'] = decks
    player['masterVolume'] = master
    player.setVolume(0.22)
    hls = await mountStream(decks[0], stream, 0, true)
    expect(load).toHaveBeenCalledWith(stream.url)
    expect(levels).toEqual([0.22 ** 2])
    player.setVolume(0.6)
    expect(decks[0].volume).toBeCloseTo(0.36)
    player.toggleMute()
    expect(decks[0].volume).toBe(0)
    player.toggleMute()
    expect(decks[0].volume).toBeCloseTo(0.36)
    player.setSleepFade(0.5)
    expect(decks[0].volume).toBeCloseTo(0.18)
    player.setRecapFade(0.25)
    expect(decks[0].volume).toBeCloseTo(0.045)
    expect(decks[1].volume).toBe(1)
  } finally {
    player['masterVolume'] = original.master
    player['decks'] = original.decks
    player['beforeMute'] = original.before
    player.volume = original.volume
    player.setSleepFade(1)
    player.setRecapFade(1)
    for (const mock of [saved, supported, load, attach]) mock.mockRestore()
    hls?.destroy()
  }
})

it('ползунок плеера, таймер и затухание меняют один выход после сведения', () => {
  const { gain, master, decks } = graph('MacIntel')
  const saved = vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
  const original = { volume: player.volume, decks: player['decks'], master: player['masterVolume'] }
  try {
    player['decks'] = decks
    player['masterVolume'] = master
    player.setVolume(0.5)
    expect(saved).toHaveBeenCalledWith('player.volume', 0.5)
    expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0.25, 2.008)
    player.setSleepFade(0.5)
    player.setRecapFade(0.5)
    expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0.0625, 2.008)
    player.setVolume(0)
    expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0, 2.008)
    expect(decks.map(deck => deck.volume)).toEqual([1, 1])
  } finally {
    player['decks'] = original.decks
    player['masterVolume'] = original.master
    player.volume = original.volume
    player.setSleepFade(1)
    player.setRecapFade(1)
    saved.mockRestore()
  }
})

it('приглушает и возвращает звук на аудиочасах, даже если JS в фоне', () => {
  const { gain, context, master } = graph('MacIntel')
  gain.value = 1
  setCallGain(master!, true)
  expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0.2, 2.8)
  gain.value = 0.45
  context.currentTime = 2.3
  setCallGain(master!, false)
  expect(gain.cancelScheduledValues).toHaveBeenLastCalledWith(2.3)
  expect(gain.setValueAtTime).toHaveBeenLastCalledWith(0.45, 2.3)
  expect(gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(1, 2.3 + 0.8)
  context.state = 'suspended'
  setCallGain(master!, true)
  expect(gain.setValueAtTime).toHaveBeenLastCalledWith(0.2, 2.3)
})
