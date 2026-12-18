import { describe, expect, it } from 'vitest'
import { formatIntro, INTRO_MAX, lyricSec, readIntro, setIntro, songSec, videoSecFor } from './clip-time'

const K = 'sc:101|clipAAAAAA1'

describe('время слов в режиме клипа', () => {
  it('песня с 12 с клипа, клип на 22 с → строка для 10 с песни', () => {
    expect(lyricSec({ video: true, videoSec: 22, introSec: 12, sonarSec: 99 }, 0)).toBe(10)
  })
  it('startSec не вычитается второй раз: плеер уже даёт абсолютное время ролика', () => {
    // ролик открыт с 40 с (startSec), currentTime = 52 → песня (вступление 12 с) на 40 с, а не на 0
    expect(lyricSec({ video: true, videoSec: 52, introSec: 12, sonarSec: 0 }, 0)).toBe(40)
  })
  it('сдвиг текста пользователя добавляется в обоих источниках', () => {
    expect(lyricSec({ video: true, videoSec: 22, introSec: 12, sonarSec: 0 }, 0.5)).toBe(10.5)
    expect(lyricSec({ video: false, videoSec: 22, introSec: 12, sonarSec: 61 }, -1)).toBe(60)
  })
  it('видео не ведёт — время музыки Sonar, видео не влияет', () => {
    expect(lyricSec({ video: false, videoSec: 500, introSec: 12, sonarSec: 7 }, 0)).toBe(7)
  })
  it('клик по строке ведёт на ту же секунду ролика, вступление не уводит в минус', () => {
    expect(videoSecFor(10, 12)).toBe(22)
    expect(songSec(videoSecFor(10, 12), 12)).toBe(10)
    expect(videoSecFor(3, -5)).toBe(0)
  })
})

describe('подстройка начала песни в клипе', () => {
  it('чтение: только ключи «ref|ролик» и разумные числа', () => {
    expect(readIntro({ [K]: 12.34, 'bad key': 3, 'sc:1|short': 4, 'sc:2|clipBBBBBB1': INTRO_MAX + 1, 'sc:3|clipCCCCCC1': 0, 'sc:4|clipDDDDDD1': 'x' }))
      .toEqual({ [K]: 12.3 })
    for (const junk of [null, 'x', 5, [1, 2]]) expect(readIntro(junk)).toEqual({})
  })
  it('запись: 0 удаляет, свежая — в конец, старые вытесняются после 200', () => {
    expect(setIntro({ [K]: 4 }, K, 0)).toEqual({})
    expect(setIntro({}, K, 9999)).toEqual({ [K]: INTRO_MAX })
    expect(setIntro({}, 'bad', 3)).toEqual({})
    let m: Record<string, number> = {}
    for (let i = 0; i < 205; i++) m = setIntro(m, `sc:${i}|clipAAAAAA1`, 1)
    const keys = Object.keys(m)
    expect(keys).toHaveLength(200)
    expect(keys[0]).toBe('sc:5|clipAAAAAA1')
    m = setIntro(m, 'sc:5|clipAAAAAA1', 2)
    expect(Object.keys(m).at(-1)).toBe('sc:5|clipAAAAAA1')
  })
  it('подпись: минуты, половинки, знак', () => {
    expect(formatIntro(12)).toBe('0:12')
    expect(formatIntro(72.5)).toBe('1:12.5')
    expect(formatIntro(-3)).toBe('−0:03')
    expect(formatIntro(0)).toBe('0:00')
  })
})
