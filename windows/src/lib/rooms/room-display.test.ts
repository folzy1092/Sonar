import { render } from 'svelte/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import RoomView from '../../pages/social/RoomView.svelte'
import { DEFAULTS, settings } from '../settings.svelte'
import type { RoomTrackDisplay, Track } from '../api'
import { newRoom } from './room-core'
import { checkedRoomDisplay, roomTrackCard, roomYtRef } from './room-display'

const A = 'yt:fixture_001', B = 'yt:fixture_002', C = 'yt:fixture_003'
const guest = (ref: string): RoomTrackDisplay => ({
  ref, title: 'Guest catalog title', artist: 'Guest catalog artist', duration_ms: 123000,
  cover_url: 'https://i.ytimg.com/vi/fixture/x.jpg',
})
function local(ref: string, title: string): Track {
  return { ref, title, artist: 'Local cached artist', duration_ms: 98000, cover_url: null,
    artists: [], album: null, url: null, explicit: false, available: false }
}
function page(byRef: Map<string, Track>, displayByRef: Map<string, RoomTrackDisplay>) {
  const host = { username: 'me', display_name: null, avatar_url: null }
  const room = newRoom('r1', host, [A, B, C], 1000)
  const noop = () => {}
  return render(RoomView, { props: {
    room, viewer: 'me', title: 'Комната', capacity: 4, names: new Map(), byRef, displayByRef,
    friends: [], inviting: [], invited: [], suggestions: [{ by: 'me', ref: C }], localPaused: false,
    serverNow: () => 1000, onop: noop, onleave: noop, ontoggle: noop, onresync: noop,
    onsuggestion: noop, oninvite: async () => false,
  } }).body
}

beforeEach(() => vi.stubGlobal('cancelAnimationFrame', () => {}))
afterEach(() => {
  vi.unstubAllGlobals()
  settings.mirror('general.language', DEFAULTS['general.language'])
})

it('room shows known public and cached metadata without treating either as playable, unknown refs stay readable', () => {
  const cached = new Map([[B, local(B, 'Cached title despite no access')], [C, local(C, C)]])
  const body = page(cached, new Map([[A, guest(A)]]))
  expect(body).toContain('Guest catalog title')
  expect(body).toContain('Guest catalog artist')
  expect(body).toContain('https://i.ytimg.com/vi/fixture/x.jpg')
  expect(body).toContain('Cached title despite no access')
  expect(body).toContain('Local cached artist')
  expect(body).toContain('Неизвестный трек')
  expect(body).toContain('YouTube Music')
  expect(body).toContain('Нет данных')
  for (const ref of [A, B, C]) expect(body).not.toContain(ref)
})

it('display metadata is exact, bounded and never includes arbitrary image URLs or playback flags', () => {
  expect(roomYtRef(A)).toBe(true)
  expect(roomYtRef('yt:fixture_001?x')).toBe(false)
  expect(roomYtRef('yt:fixture_001\n')).toBe(false)
  expect(checkedRoomDisplay(A, guest(B))).toBeNull()
  expect(checkedRoomDisplay(A, {...guest(A), title: A})).toBeNull()
  expect(checkedRoomDisplay(A, {...guest(A), title: 'x'.repeat(5000)})).toBeNull()
  expect(checkedRoomDisplay(A, {...guest(A), cover_url: 'https://i.ytimg.com.evil.invalid/a', duration_ms: Infinity}))
    .toMatchObject({cover_url: null, duration_ms: 0})
  expect(roomTrackCard(A, local(B, 'Wrong ref'), guest(A))).toMatchObject({ title: 'Guest catalog title', known: true })
  expect(roomTrackCard(A, local(A, 'Actual title'), guest(A))).toMatchObject({ title: 'Actual title', known: true })
  expect(Object.hasOwn(checkedRoomDisplay(A, {...guest(A), available: true})!, 'available')).toBe(false)
})

it('missing names stay translated in every desktop language', () => {
  for (const locale of ['en', 'uk', 'de', 'es', 'pl'] as const) {
    settings.mirror('general.language', locale)
    const body = page(new Map(), new Map())
    expect(body).not.toContain('Неизвестный трек')
    expect(body).not.toContain('Нет данных')
    expect(body).not.toContain(A)
  }
})
