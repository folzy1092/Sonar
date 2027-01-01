import { describe, expect, it } from 'vitest'
import { GLIDE_MS, glideRate, needsGlide, planSpeed, syncSpeedFlags } from './rate-glide'

describe('глайд скорости после сведения', () => {
  it('начало — старая скорость, конец и дальше — цель', () => {
    expect(glideRate(1.12, 1, 0)).toBeCloseTo(1.12, 9)
    expect(glideRate(1.12, 1, GLIDE_MS)).toBe(1)
    expect(glideRate(1.12, 1, GLIDE_MS * 3)).toBe(1)
  })

  it('ease-out: на полпути уже больше половины пути, и всегда монотонно', () => {
    expect(glideRate(1, 2, GLIDE_MS / 2)).toBeGreaterThan(1.5)
    let prev = 1
    for (let ms = 0; ms <= GLIDE_MS; ms += 40) {
      const r = glideRate(1, 2, ms)
      expect(r).toBeGreaterThanOrEqual(prev)
      prev = r
    }
    // вниз — зеркально
    expect(glideRate(2, 1, GLIDE_MS / 2)).toBeLessThan(1.5)
  })

  it('отрицательное время — как начало', () => {
    expect(glideRate(1.2, 1, -100)).toBeCloseTo(1.2, 9)
  })

  it('микро-разница скоростей — без глайда', () => {
    expect(needsGlide(1, 1)).toBe(false)
    expect(needsGlide(1.005, 1)).toBe(false)
    expect(needsGlide(1.12, 1)).toBe(true)
  })
})

describe('planSpeed — повторный applySpeed во время выезда не прыгает', () => {
  it('выезда нет: прыжок только без просьбы о выезде или при микро-разнице', () => {
    expect(planSpeed(0.97, 1, null, true, false)).toBe('glide')
    expect(planSpeed(0.97, 1, null, false, false)).toBe('set')
    expect(planSpeed(1.005, 1, null, true, false)).toBe('set')
    expect(planSpeed(0.9, 1, null, true, true)).toBe('set')
  })

  it('выезд идёт, цель та же — не трогаем', () => {
    expect(planSpeed(0.98, 1, 1, false, false)).toBe('keep')
  })

  it('выезд идёт, приехал свой звук трека (новая цель) — выезд перенаправлен, а не оборван прыжком', () => {
    expect(planSpeed(0.98, 1.12, 1, false, false)).toBe('glide')
    expect(planSpeed(0.98, 1.12, 1, true, false)).toBe('glide')
  })

  it('выезд идёт, новая цель почти равна текущей скорости — ставим сразу (разницу не слышно)', () => {
    expect(planSpeed(1.003, 1.0, 1.12, false, false)).toBe('set')
  })
})

describe('syncSpeedFlags — тон и базовая скорость при любом шаге, в том числе keep', () => {
  it.each([true, false])('на 1× переключатель связи оставляет режим дека %s', (preservesPitch) => {
    const el = { preservesPitch, playbackRate: 1, defaultPlaybackRate: 1 }
    syncSpeedFlags(el, !preservesPitch, 1)
    expect(el.preservesPitch).toBe(preservesPitch)
  })

  it('выезд идёт к той же цели (keep), а связь тона переключили — preservesPitch обновляется', () => {
    const el = { preservesPitch: true, playbackRate: 0.98, defaultPlaybackRate: 1 }
    expect(planSpeed(0.98, 1, 1, false, false)).toBe('keep')
    syncSpeedFlags(el, false, 1)
    expect(el.preservesPitch).toBe(false)
  })

  it('перед уходом с 1× выставляем выбранную связь и базовую скорость', () => {
    const el = { preservesPitch: true, playbackRate: 1, defaultPlaybackRate: 1 }
    syncSpeedFlags(el, false, 1.12)
    expect(el).toEqual({ preservesPitch: false, playbackRate: 1, defaultPlaybackRate: 1.12 })
  })

  it('совпадающее не пишем: каждая запись — перестройка растяжки', () => {
    const writes: string[] = []
    const el = {
      playbackRate: 1,
      get preservesPitch() {
        return true
      },
      set preservesPitch(_v: boolean) {
        writes.push('pitch')
      },
      get defaultPlaybackRate() {
        return 1
      },
      set defaultPlaybackRate(_v: number) {
        writes.push('rate')
      },
    }
    syncSpeedFlags(el, true, 1)
    expect(writes).toEqual([])
  })
})
