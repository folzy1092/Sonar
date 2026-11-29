import { describe, expect, it } from 'vitest'
import { coverCandidates, trackCoverName } from './cover-save'

describe('скачать обложку: крупная копия, потом исходная', () => {
  it('SoundCloud — оригинал', () => {
    expect(coverCandidates('https://i1.sndcdn.com/artworks-abc-t500x500.jpg')).toEqual([
      'https://i1.sndcdn.com/artworks-abc-original.jpg',
      'https://i1.sndcdn.com/artworks-abc-t500x500.jpg',
    ])
    expect(coverCandidates('https://i1.sndcdn.com/avatars-xyz-large.jpg')[0]).toBe('https://i1.sndcdn.com/avatars-xyz-original.jpg')
  })

  it('Яндекс — 1000x1000 вместо размера и шаблона', () => {
    expect(coverCandidates('https://avatars.yandex.net/get-music-content/1/a.b/400x400')[0]).toBe(
      'https://avatars.yandex.net/get-music-content/1/a.b/1000x1000',
    )
    expect(coverCandidates('https://avatars.yandex.net/get-music-content/1/a.b/%%')[0]).toBe(
      'https://avatars.yandex.net/get-music-content/1/a.b/1000x1000',
    )
  })

  it('YouTube и Spotify', () => {
    expect(coverCandidates('https://lh3.googleusercontent.com/abc=w120-h120-l90-rj')[0]).toBe('https://lh3.googleusercontent.com/abc=w1200-h1200-l90-rj')
    expect(coverCandidates('https://i.ytimg.com/vi/ID/hqdefault.jpg')[0]).toBe('https://i.ytimg.com/vi/ID/maxresdefault.jpg')
    expect(coverCandidates('https://i.scdn.co/image/ab67616d00001e02ffff')[0]).toBe('https://i.scdn.co/image/ab67616d0000b273ffff')
    expect(coverCandidates('https://i.scdn.co/image/ab67616100005174eeee')[0]).toBe('https://i.scdn.co/image/ab6761610000e5ebeeee')
  })

  it('уже крупная или незнакомый сервис — одна ссылка; не https и пусто — ничего', () => {
    expect(coverCandidates('https://i.scdn.co/image/ab67616d0000b273ffff')).toEqual(['https://i.scdn.co/image/ab67616d0000b273ffff'])
    expect(coverCandidates('https://example.com/a.png')).toEqual(['https://example.com/a.png'])
    expect(coverCandidates('http://example.com/a.png')).toEqual([])
    expect(coverCandidates(null)).toEqual([])
    expect(coverCandidates('/cover?ref=sc:1')).toEqual([])
  })

  it('имя файла — «Артист — Название»', () => {
    expect(trackCoverName({ artist: 'Kai', title: 'Night' })).toBe('Kai — Night')
    expect(trackCoverName({ artist: '', title: 'Night' })).toBe('Night')
  })
})
