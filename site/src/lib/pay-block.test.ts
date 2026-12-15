import { describe, expect, it } from 'vitest'
import { NO_DEEP, type AccountSession, type DeepStatus } from './account-subscription'
import { blockReason, ownStatus, type BlockInput } from './pay-block'
import type { PlanId } from './plans'

const NOW = Date.UTC(2026, 11, 15, 12)
const DAY = 24 * 60 * 60 * 1000
const UNTIL = NOW + 30 * DAY

const own = (plan: PlanId, until = UNTIL): DeepStatus => ({ deep: true, plan, until, via: 'own' })
const viewer = (deep: DeepStatus, username = 'testnick'): AccountSession => ({ username, deep })

const input = (patch: Partial<BlockInput> = {}): BlockInput => ({
  username: 'testnick',
  agreed: true,
  plan: 'pod',
  viewer: viewer(own('pod')),
  now: NOW,
  ...patch,
})

describe('blockReason', () => {
  it('нет ника — «укажи аккаунт»', () => {
    expect(blockReason(input({ username: '' }))).toEqual({ kind: 'user' })
  })

  it('нет согласия — «отметь согласие»', () => {
    expect(blockReason(input({ agreed: false }))).toEqual({ kind: 'agree' })
  })

  it('нет ника и нет согласия — первым ник', () => {
    expect(blockReason(input({ username: '', agreed: false }))).toEqual({ kind: 'user' })
  })

  it('согласие важнее закрытого тарифа', () => {
    expect(blockReason(input({ plan: 'ping', agreed: false }))).toEqual({ kind: 'agree' })
  })

  it('тариф ниже своего живого — причина с текущим тарифом и датой', () => {
    expect(blockReason(input({ plan: 'echo' }))).toEqual({ kind: 'lower', plan: 'pod', until: UNTIL })
    expect(blockReason(input({ plan: 'ping' }))).toEqual({ kind: 'lower', plan: 'pod', until: UNTIL })
  })

  it('равный тариф — можно', () => {
    expect(blockReason(input({ plan: 'pod' }))).toBeNull()
  })

  it('выше — можно', () => {
    expect(blockReason(input({ plan: 'fleet' }))).toBeNull()
  })

  it('чужой ник при закрытом бы тарифе — причины нет, чужую подписку не раскрываем', () => {
    expect(blockReason(input({ username: 'friend', plan: 'ping' }))).toBeNull()
  })

  it('не вошёл или /api/web/me не ответил — причины нет', () => {
    expect(blockReason(input({ viewer: null, plan: 'ping' }))).toBeNull()
  })

  it('«@» и регистр в поле не мешают: ник всё равно свой', () => {
    expect(blockReason(input({ username: '@TestNick', plan: 'ping' }))).toEqual({ kind: 'lower', plan: 'pod', until: UNTIL })
  })

  it('своя подписка кончилась — можно любой тариф', () => {
    expect(blockReason(input({ plan: 'ping', viewer: viewer(own('pod', NOW - 1)) }))).toBeNull()
    expect(blockReason(input({ plan: 'ping', viewer: viewer(own('pod', NOW)) }))).toBeNull()
  })

  it('место в чужой подписке не считается', () => {
    const seat: DeepStatus = { deep: true, plan: 'pod', until: UNTIL, via: 'seat' }
    expect(blockReason(input({ plan: 'ping', viewer: viewer(seat) }))).toBeNull()
  })

  it('нет подписки — можно', () => {
    expect(blockReason(input({ plan: 'ping', viewer: viewer(NO_DEEP) }))).toBeNull()
  })
})

describe('ownStatus', () => {
  const v = viewer(own('echo'))

  it('свой ник (с «@» и в другом регистре) — подписка вошедшего', () => {
    expect(ownStatus('testnick', v)).toEqual(own('echo'))
    expect(ownStatus('@TESTNICK', v)).toEqual(own('echo'))
  })

  it('чужой, пустой ник и «не вошёл» — подписки нет', () => {
    expect(ownStatus('friend', v)).toEqual(NO_DEEP)
    expect(ownStatus('', v)).toEqual(NO_DEEP)
    expect(ownStatus('testnick', null)).toEqual(NO_DEEP)
  })
})
