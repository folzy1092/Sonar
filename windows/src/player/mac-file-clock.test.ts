import { expect, it } from 'vitest'
import { MacFileClock } from './mac-file-clock'

function fixture() {
  const clock = new MacFileClock()
  const el = Object.assign(new EventTarget(), {
    currentSrc: 'http://127.0.0.1/file', currentTime: 0, playbackRate: 1,
    paused: false, seeking: false, readyState: 4,
  })
  let now = 0
  clock.observe(el as HTMLAudioElement, () => now)
  const emit = (name: string) => el.dispatchEvent(new Event(name))
  const sample = (age: number, time: number) => {
    now = age
    el.currentTime = time
    emit('timeupdate')
  }
  return { el, clock, emit, sample }
}

it('измеряет прямой файл после выравнивания часов, не переносит задержку на MediaSource', () => {
  const { el, clock, emit, sample } = fixture()
  emit('playing')
  sample(.25, .15)
  expect(clock.delay(el)).toBe(.36)
  sample(1, .602)
  expect(clock.delay(el)).toBeCloseTo(.398)
  expect(clock.delay({ currentSrc: 'blob:tauri://localhost/1' })).toBe(0)
  sample(1.25, .93)
  expect(clock.delay(el)).toBeCloseTo(.398)
})

it('не вводит компенсацию там, где WebKit сразу выдаёт звук', () => {
  const { clock, el, emit, sample } = fixture()
  emit('playing')
  sample(1, .975)
  expect(clock.delay(el)).toBe(0)
})

it.each(['pause', 'seeking', 'waiting', 'emptied', 'ratechange'])('пропускает прерванный запуск %s', type => {
  const { el, clock, emit, sample } = fixture()
  emit('playing')
  emit(type)
  sample(1, .99)
  expect(clock.delay(el)).toBe(.36)
})
