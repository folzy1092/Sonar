import { describe, expect, it } from 'vitest'
import {
  agoParts,
  artistShares,
  artistTarget,
  formatDuration,
  hasContent,
  listenParts,
  liveKey,
  livePosition,
  nickFromInput,
  profileCovers,
  readLikesPage,
  readPick,
  readLook,
  readPlaylistTracks,
  readProfile,
  rhythmSummary,
  safeImage,
  servicePage,
  showcaseTarget,
  trackHref,
} from './profile'
import { decodeShare } from './share-link'

const EMPTY = {
  avatarUrl: null,
  now: 0,
  nowPlaying: null,
  lastPlayed: null,
  stats: null,
  topArtists: [],
  likes: null,
  playlists: null,
  playlistCount: 0,
  showcase: [],
  friends: null,
  rhythm: null,
  topTracks: [],
  deep: false,
  look: null,
  private: [],
}

describe('readProfile', () => {
  it('reads a bare profile header', () => {
    const r = readProfile(200, { username: 'mira', display_name: ' Мира ', number: 7, created_at: 1_700_000_000_000 }, 'mira')
    expect(r).toEqual({
      kind: 'found',
      profile: { username: 'mira', displayName: 'Мира', number: 7, createdAt: 1_700_000_000_000, ...EMPTY },
    })
    if (r.kind === 'found') {
      expect(hasContent(r.profile)).toBe(false)
    }
  })

  it('reads the open sections', () => {
    const r = readProfile(
      200,
      {
        username: 'nika',
        avatar_url: 'https://try-sonar.ru/api/public/avatars/abcDEF0123456789abcDEF0123456789',
        now: 1_000_500,
        now_playing: { ref: 'sc:2', title: 'новый', artist: 'одиссея', cover_url: null, duration_ms: 93000, position_ms: 1000, updated_at: 1_000_000 },
        stats: { plays: 5, total_ms: 300_000, tracks: 3, artists: 2, streak_days: 3 },
        top_artists: [{ name: 'одиссея', plays: 3, cover_url: 'https://c/0' }, { name: '' }],
        likes: { count: 2, tracks: [{ ref: 'sc:2', title: 'новый', cover_url: 'https://i1.sndcdn.com/a.jpg' }, { title: '' }] },
        playlists: [{ id: 'pl_a', name: 'Ночь', track_count: 3, duration_ms: 3000, covers: ['https://c/1', 'javascript:x'] }],
        playlist_count: 1,
        showcase: [{ kind: 'track', ref: 'sc:2', title: 'новый', cover_url: 'data:x' }],
        private: ['stats', 'junk'],
      },
      'nika',
    )
    if (r.kind !== 'found') throw new Error(r.kind)
    const p = r.profile
    expect(p.nowPlaying).toEqual({
      ref: 'sc:2', title: 'новый', artist: 'одиссея', coverUrl: null, durationMs: 93000, positionMs: 1000, updatedAt: 1_000_000,
    })
    expect(p.avatarUrl).toBe('https://try-sonar.ru/api/public/avatars/abcDEF0123456789abcDEF0123456789')
    expect(p.now).toBe(1_000_500)
    expect(p.stats?.streakDays).toBe(3)
    expect(p.topArtists).toEqual([{ name: 'одиссея', plays: 3, coverUrl: 'https://c/0', ref: null }])
    expect(p.likes?.count).toBe(2)
    expect(p.likes?.tracks.map((t) => t.coverUrl)).toEqual(['https://i1.sndcdn.com/a.jpg'])
    expect(p.playlists?.[0].covers).toEqual(['https://c/1'])
    expect(p.showcase[0].coverUrl).toBeNull()
    expect(p.private).toEqual(['stats'])
    expect(hasContent(p)).toBe(true)
  })

  it('drops zeroed sections instead of drawing zeros', () => {
    const r = readProfile(200, { stats: { plays: 0 }, likes: { count: 0, tracks: [] }, playlists: [] }, 'zero')
    if (r.kind !== 'found') throw new Error(r.kind)
    expect([r.profile.stats, r.profile.likes, r.profile.playlists]).toEqual([null, null, null])
    expect(hasContent(r.profile)).toBe(false)
  })

  it('reads friends: up to 8, only valid nicks, https avatars', () => {
    const users = Array.from({ length: 10 }, (_, i) => ({ username: `u${i}x`, display_name: '', avatar_url: 'javascript:x' }))
    const r = readProfile(200, { username: 'mira', friends: { count: 12, users: [{ username: 'bad nick' }, ...users] } }, 'mira')
    if (r.kind !== 'found') throw new Error(r.kind)
    expect(r.profile.friends?.count).toBe(12)
    expect(r.profile.friends?.users).toHaveLength(8)
    expect(r.profile.friends?.users[0]).toEqual({ username: 'u0x', displayName: 'u0x', avatarUrl: null })
    const none = readProfile(200, { username: 'mira', friends: null }, 'mira')
    expect(none.kind === 'found' && none.profile.friends).toBeNull()
  })

  it('treats 404 as a missing profile', () => {
    expect(readProfile(404, { error: 'not_found' }, 'mira')).toEqual({ kind: 'missing' })
  })

  it('treats other statuses and junk bodies as an error', () => {
    expect(readProfile(500, {}, 'mira').kind).toBe('error')
    expect(readProfile(200, null, 'mira').kind).toBe('error')
    expect(readProfile(200, 'oops', 'mira').kind).toBe('error')
    expect(readProfile(200, [], 'mira').kind).toBe('error')
  })

  it('falls back on junk fields instead of breaking', () => {
    const r = readProfile(200, { display_name: '', number: -1, created_at: 'x', top_artists: 'x', showcase: {} }, 'mira')
    expect(r).toEqual({
      kind: 'found',
      profile: { username: 'mira', displayName: 'mira', number: null, createdAt: null, ...EMPTY },
    })
  })
})

describe('helpers', () => {
  it('lets only https images through', () => {
    expect(safeImage('https://i.scdn.co/a.jpg')).toBe('https://i.scdn.co/a.jpg')
    expect(safeImage('http://x/a.jpg')).toBeNull()
    expect(safeImage('javascript:alert(1)')).toBeNull()
    expect(safeImage('https://x/"onerror=')).toBeNull()
  })

  it('formats durations', () => {
    expect(formatDuration(93_000)).toBe('1:33')
    expect(formatDuration(3_725_000)).toBe('1:02:05')
  })

  it('shows listening time in hours or minutes', () => {
    expect(listenParts(300_000)).toEqual({ unit: 'min', n: 5 })
    expect(listenParts(10_000)).toEqual({ unit: 'min', n: 1 })
    expect(listenParts(7_300_000)).toEqual({ unit: 'h', n: 2 })
  })

  const found = (body: Record<string, unknown>) => {
    const r = readProfile(200, body, 'mira')
    if (r.kind !== 'found') throw new Error(r.kind)
    return r.profile
  }

  it('counts the live position from the server snapshot and the time the page is open', () => {
    const t = found({ now_playing: { ref: 'sc:1', title: 'x', duration_ms: 60_000, position_ms: 10_000, updated_at: 5_000 } }).nowPlaying!
    expect(livePosition(t, 8_000, 0)).toBe(13_000)
    expect(livePosition(t, 8_000, 2_500)).toBe(15_500)
    expect(livePosition(t, 8_000, 999_000)).toBe(60_000) // дальше конца трека полоска не идёт
    expect(livePosition(t, 1_000, 0)).toBe(10_000) // часы сервера «раньше» снимка — ничего не прибавляем
  })

  it('reads the last played track and tells how long ago', () => {
    const p = found({ now: 7_500_000, last_played: { at: 300_000, track: { ref: 'ym:5', title: 'вчера' } } })
    expect(p.lastPlayed?.track.title).toBe('вчера')
    expect(hasContent(p)).toBe(true)
    expect(liveKey(p)).toBe('last:ym:5')
    expect(agoParts(p.now - p.lastPlayed!.at)).toEqual({ n: 2, unit: 'hour' })
    expect(agoParts(30_000)).toBeNull()
    expect(agoParts(5 * 60_000)).toEqual({ n: 5, unit: 'minute' })
    expect(agoParts(50 * 3_600_000)).toEqual({ n: 2, unit: 'day' })
    expect(found({ last_played: { at: 0, track: { title: 'x' } } }).lastPlayed).toBeNull()
  })

  it('picks the covers a profile is recognised by, without repeats', () => {
    const p = found({
      now_playing: { ref: 'sc:1', title: 'a', cover_url: 'https://c/now' },
      top_artists: [{ name: 'x', cover_url: 'https://c/now' }, { name: 'y', cover_url: 'https://c/y' }, { name: 'z' }],
      likes: { count: 1, tracks: [{ ref: 'sc:2', title: 'b', cover_url: 'https://c/like' }] },
    })
    expect(profileCovers(p)).toEqual(['https://c/now', 'https://c/y', 'https://c/like'])
    expect(profileCovers(p, 1)).toEqual(['https://c/now'])
    expect(liveKey(p)).toBe('now:sc:1:a')
  })

  it('links a track to its page only when the service and id are known', () => {
    const track = { ref: 'sc:123', title: 'новый', artist: 'одиссея', coverUrl: 'https://i1.sndcdn.com/a.jpg', durationMs: 93_400 }
    const link = trackHref(track, '/en/t/')
    expect(link?.startsWith('/en/t/#')).toBe(true)
    expect(decodeShare(link!.split('#')[1])).toMatchObject({ t: 'новый', a: 'одиссея', src: 'sc', ids: { sc: '123' }, d: 93, c: track.coverUrl })
    expect(trackHref({ ...track, ref: 'local:1' }, '/t/')).toBeNull()
    expect(trackHref({ ...track, ref: 'sc:abc' }, '/t/')).toBeNull()
    expect(trackHref({ ...track, ref: '' }, '/t/')).toBeNull()
    // чужая обложка в ссылку не попадает, сама ссылка остаётся
    expect(decodeShare(trackHref({ ...track, coverUrl: 'https://evil.example/x.png' }, '/t/')!.split('#')[1])?.c).toBeUndefined()
  })
})

describe('куда ведут клики профиля', () => {
  const show = (kind: string, ref: string, title = 'Название', subtitle = 'Автор') => ({ kind, ref, title, subtitle, coverUrl: null })

  it('reads the artist ref the server sends', () => {
    const r = readProfile(200, { username: 'mira', top_artists: [{ name: 'Mira', plays: 2, ref: 'yma:42' }, { name: 'Nik', plays: 1, ref: '  ' }] }, 'mira')
    expect(r.kind === 'found' && r.profile.topArtists.map((a) => a.ref)).toEqual(['yma:42', null])
  })

  it('turns an artist or album ref into a service page, only for known id shapes', () => {
    expect(servicePage('yma:42')).toBe('https://music.yandex.ru/artist/42')
    expect(servicePage('ymalb:7')).toBe('https://music.yandex.ru/album/7')
    expect(servicePage('spa:0OdUWJ0sBjDrqHygGUXeCF')).toBe('https://open.spotify.com/artist/0OdUWJ0sBjDrqHygGUXeCF')
    expect(servicePage('spalb:0OdUWJ0sBjDrqHygGUXeCF')).toBe('https://open.spotify.com/album/0OdUWJ0sBjDrqHygGUXeCF')
    expect(servicePage('yta:UC-abc_123')).toBe('https://music.youtube.com/channel/UC-abc_123')
    expect(servicePage('ytalb:MPREb_x1')).toBe('https://music.youtube.com/browse/MPREb_x1')
    // у SoundCloud страницы по числовому id нет, а чужой текст в адрес не пускаем
    expect(servicePage('sca:123')).toBeNull()
    expect(servicePage('yma:12/../../x')).toBeNull()
    expect(servicePage('spa:short')).toBeNull()
    expect(servicePage('')).toBeNull()
  })

  it('opens an artist in the service, or searches by name when there is no ref', () => {
    expect(artistTarget({ name: 'Mira', ref: 'yma:42' })).toEqual({ url: 'https://music.yandex.ru/artist/42', external: true })
    expect(artistTarget({ name: 'Ми ра&x', ref: 'sca:9' })).toEqual({
      url: `https://soundcloud.com/search/people?q=${encodeURIComponent('Ми ра&x')}`,
      external: true,
    })
    expect(artistTarget({ name: '   ', ref: null })).toBeNull()
  })

  it('leads a showcase track to its own page, an album to the service, and leaves the playlist to the profile', () => {
    const track = showcaseTarget(show('track', 'sc:123'), '/t/')
    expect(track?.external).toBe(false)
    expect(decodeShare(track!.url.split('#')[1])).toMatchObject({ t: 'Название', a: 'Автор', ids: { sc: '123' } })
    expect(showcaseTarget(show('album', 'ymalb:7'), '/t/')).toEqual({ url: 'https://music.yandex.ru/album/7', external: true })
    expect(showcaseTarget(show('artist', 'sca:5', 'Mira', ''), '/t/')?.url).toBe('https://soundcloud.com/search/people?q=Mira')
    expect(showcaseTarget(show('album', 'scalb:5', 'LP', 'Band'), '/t/')?.url).toBe('https://soundcloud.com/search/albums?q=LP%20Band')
    // трек без сервиса (локальный файл) всё равно не мёртвый: поиск по названию
    expect(showcaseTarget(show('track', 'local:1'), '/t/')?.url).toBe('https://soundcloud.com/search/sounds?q=%D0%9D%D0%B0%D0%B7%D0%B2%D0%B0%D0%BD%D0%B8%D0%B5%20%D0%90%D0%B2%D1%82%D0%BE%D1%80')
    expect(showcaseTarget(show('playlist', 'pl_1'), '/t/')).toBeNull()
  })

  it('reads a page of likes and an open playlist, and refuses a broken answer', () => {
    const tracks = [{ ref: 'sc:1', title: 'a', artist: 'b' }, { title: '' }]
    expect(readLikesPage(200, { count: 60, tracks, next: 58 })).toMatchObject({ next: 58, tracks: [{ ref: 'sc:1', title: 'a' }] })
    expect(readLikesPage(200, { count: 3, tracks, next: null })?.next).toBeNull()
    expect(readLikesPage(404, null)).toBeNull()
    expect(readLikesPage(200, 'x')).toBeNull()
    expect(readPlaylistTracks(200, { name: ' Ночь ', tracks, truncated: true })).toMatchObject({ name: 'Ночь', truncated: true })
    expect(readPlaylistTracks(200, { name: 'Ночь', tracks: 'x' })?.tracks).toEqual([])
    expect(readPlaylistTracks(404, null)).toBeNull()
  })
})

describe('Э5: ритм, топ недели, Deep, 404', () => {
  it('reads the rhythm only as 30 days with some music', () => {
    const days = Array.from({ length: 30 }, (_, i) => (i === 29 ? 42.4 : i === 3 ? -5 : 0))
    const r = readProfile(200, { username: 'mira', listening_rhythm: days, deep: true }, 'mira')
    if (r.kind !== 'found') throw new Error('found')
    expect(r.profile.rhythm?.length).toBe(30)
    expect(r.profile.rhythm?.[29]).toBe(42)
    expect(r.profile.rhythm?.[3]).toBe(0)
    expect(r.profile.deep).toBe(true)
    const none = readProfile(200, { username: 'mira', listening_rhythm: new Array(30).fill(0), deep: 'yes' }, 'mira')
    if (none.kind !== 'found') throw new Error('found')
    expect(none.profile.rhythm).toBeNull()
    expect(none.profile.deep).toBe(false)
    const short = readProfile(200, { username: 'mira', listening_rhythm: [5, 5] }, 'mira')
    expect(short.kind === 'found' && short.profile.rhythm).toBeNull()
  })

  it('reads top tracks of the week, up to 5, and counts them as content', () => {
    const tracks = Array.from({ length: 7 }, (_, i) => ({ ref: `sc:${i}`, title: `t${i}`, artist: 'a', plays: 7 - i, cover_url: 'http://x' }))
    const r = readProfile(200, { username: 'mira', top_tracks: [...tracks, { title: '' }] }, 'mira')
    if (r.kind !== 'found') throw new Error('found')
    expect(r.profile.topTracks.map((t) => t.plays)).toEqual([7, 6, 5, 4, 3])
    expect(r.profile.topTracks[0].coverUrl).toBeNull()
    expect(hasContent(r.profile)).toBe(true)
  })

  it('sums up the rhythm and the artist shares', () => {
    expect(rhythmSummary([0, 30, 0, 90])).toEqual({ active: 2, avgMin: 60, max: 90 })
    expect(rhythmSummary([0, 0])).toEqual({ active: 0, avgMin: 0, max: 0 })
    const a = (plays: number) => ({ name: 'x', plays, coverUrl: null, ref: null })
    expect(artistShares([a(3), a(1)], 400)).toEqual([1, 0])
    expect(artistShares([a(61), a(44)], 412)).toEqual([15, 11])
    expect(artistShares([a(3)], 0)).toBeNull()
  })

  it('reads the 404 chart pick only from a 200 with a track', () => {
    expect(readPick(200, { track: { ref: 'sc:1', title: 'Зомби', artist: 'A', cover_url: 'https://c/z' } })?.title).toBe('Зомби')
    expect(readPick(204, null)).toBeNull()
    expect(readPick(200, { track: { title: '' } })).toBeNull()
    expect(readPick(500, { track: { title: 'x' } })).toBeNull()
  })

  it('turns the nick search input into a profile nick', () => {
    expect(nickFromInput(' @Mira ')).toBe('mira')
    expect(nickFromInput('https://try-sonar.ru/@nika.k?x=1')).toBe('nika.k')
    expect(nickFromInput('mi')).toBeNull()
    expect(nickFromInput('<script>')).toBeNull()
    expect(nickFromInput('')).toBeNull()
  })
})

describe('вид шапки (look)', () => {
  it('reads colours, effect, text, links and https images', () => {
    const look = readLook({
      color: 'violet',
      nick_color2: 'pink',
      nick_effect: 'neon',
      status: ' слушаю ',
      bio: 'о себе',
      links: [
        { kind: 'telegram', url: 'https://t.me/folzy' },
        { kind: 'site', url: 'javascript:alert(1)' },
        { kind: 'evil', url: 'https://x.y' },
      ],
      banner_url: 'https://try-sonar.ru/api/public/users/mira/banner?v=1',
      background_url: 'http://insecure.example/bg',
    })
    expect(look).toEqual({
      color: '#8b5cf6',
      color2: '#f472b6',
      effect: 'neon',
      status: 'слушаю',
      bio: 'о себе',
      links: [{ kind: 'telegram', url: 'https://t.me/folzy' }],
      bannerUrl: 'https://try-sonar.ru/api/public/users/mira/banner?v=1',
      backgroundUrl: null,
    })
  })

  it('falls back on unknown values', () => {
    expect(readLook({ color: '#000', nick_effect: 'blink', links: 'x' })).toMatchObject({ color: null, effect: 'none', links: [] })
    expect(readLook(null)).toBeNull()
  })

  it('profile carries look from the response', () => {
    const r = readProfile(200, { username: 'mira', look: { nick_effect: 'shimmer' } }, 'mira')
    expect(r.kind === 'found' && r.profile.look?.effect).toBe('shimmer')
  })
})
