import { expect, it } from 'vitest'
import { matchesMoment, momentBody, messageMoments, momentLink, momentTime } from './moment'

const m = { ref:'sc:42', at:62500, duration:180000 }
const token = 'sonar://track/sc:42?at=62500&duration=180000'

it('сохраняет миллисекунды на ПК и iPhone, повтор ссылки не дублирует кнопку', () => {
  expect(momentLink(m)).toBe(token)
  expect(messageMoments('послушай\n' + token + ' ' + token)).toEqual([m])
  expect(momentBody('слова\n' + token, [m])).toBe('слова')
  expect(momentBody(token + '&x=1', [m])).toBe(token + '&x=1')
  expect(momentTime(m.at)).toBe('1:02')
  expect(matchesMoment(m, m.ref, 179000, false)).toBe(true)
})

it('отказывается от локального файла, подмены источника, отрывка и позиции за концом', () => {
  expect(momentLink({...m, ref:'local:42'})).toBeNull()
  for (const bad of ['at=-4', 'at=0', 'at=180000', 'at=00002', 'at=1.3', 'at=12&at=13']) {
    expect(messageMoments(token.replace('at=62500',bad))).toEqual([])
  }
  expect(messageMoments(token + '&x=1')).toEqual([])
  expect(matchesMoment(m, 'ym:42', 180000, false)).toBe(false)
  expect(matchesMoment(m, m.ref, 180000, true)).toBe(false)
  expect(matchesMoment(m, m.ref, 178999, false)).toBe(false)
  expect(matchesMoment({...m,at:179999}, m.ref, 179999, false)).toBe(false)
})
