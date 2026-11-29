import { describe, expect, it } from 'vitest'
import { coverCandidates } from './cover-save'
import { neededPx, retryFullCover, sizedCover } from './cover-size'

describe('обложка нужного размера', () => {
  it('SoundCloud: миниатюре — large (100), плитке — t200 / t300, большой — как есть', () => {
    const big = 'https://i1.sndcdn.com/artworks-000-t500x500.jpg'
    expect(sizedCover(big, 46)).toBe('https://i1.sndcdn.com/artworks-000-large.jpg')
    expect(sizedCover(big, 92)).toBe('https://i1.sndcdn.com/artworks-000-large.jpg')
    expect(sizedCover(big, 176)).toBe('https://i1.sndcdn.com/artworks-000-t200x200.jpg')
    expect(sizedCover(big, 300)).toBe('https://i1.sndcdn.com/artworks-000-t300x300.jpg')
    expect(sizedCover(big, 352)).toBe(big)
    expect(sizedCover('https://i1.sndcdn.com/a-t500x500.png?x=1', 40)).toBe('https://i1.sndcdn.com/a-large.png?x=1')
    // уже маленькая — не трогаем (и не увеличиваем)
    expect(sizedCover('https://i1.sndcdn.com/a-large.jpg', 300)).toBe('https://i1.sndcdn.com/a-large.jpg')
  })

  it('Яндекс, YouTube Music, Spotify', () => {
    expect(sizedCover('https://avatars.yandex.net/get-music-content/1/a/400x400', 46)).toBe('https://avatars.yandex.net/get-music-content/1/a/50x50')
    expect(sizedCover('https://avatars.yandex.net/get-music-content/1/a/400x400', 176)).toBe('https://avatars.yandex.net/get-music-content/1/a/200x200')
    expect(sizedCover('https://avatars.yandex.net/get-music-content/1/a/400x400', 640)).toBe('https://avatars.yandex.net/get-music-content/1/a/400x400')
    expect(sizedCover('https://lh3.googleusercontent.com/abc=w544-h544-l90-rj', 92)).toBe('https://lh3.googleusercontent.com/abc=w120-h120-l90-rj')
    expect(sizedCover('https://lh3.googleusercontent.com/abc=w60-h60-l90-rj', 92)).toBe('https://lh3.googleusercontent.com/abc=w60-h60-l90-rj')
    expect(sizedCover('https://i.scdn.co/image/ab67616d0000b273deadbeef', 46)).toBe('https://i.scdn.co/image/ab67616d00004851deadbeef')
    expect(sizedCover('https://i.scdn.co/image/ab67616d0000b273deadbeef', 200)).toBe('https://i.scdn.co/image/ab67616d00001e02deadbeef')
    expect(sizedCover('https://i.scdn.co/image/ab6761610000e5ebdeadbeef', 100)).toBe('https://i.scdn.co/image/ab6761610000f178deadbeef')
  })

  it('чужое, локальное и мусор — как есть', () => {
    for (const u of ['http://127.0.0.1:5000/cover?u=x', 'https://example.com/a-t500x500.jpg', 'data:image/png;base64,AA', 'https://i.ytimg.com/vi/x/hqdefault.jpg', ''])
      expect(sizedCover(u, 40)).toBe(u)
    expect(sizedCover('https://i1.sndcdn.com/a-t500x500.jpg', 0)).toBe('https://i1.sndcdn.com/a-t500x500.jpg')
    expect(sizedCover('https://i1.sndcdn.com/a-t500x500.jpg', Number.NaN)).toBe('https://i1.sndcdn.com/a-t500x500.jpg')
  })

  it('плотность экрана — не больше 2', () => {
    expect(neededPx(46, 1)).toBe(46)
    expect(neededPx(46, 1.5)).toBe(69)
    expect(neededPx(46, 3)).toBe(92)
  })

  it('«Скачать обложку» из уменьшенной ссылки всё равно берёт самую крупную', () => {
    for (const u of ['https://i1.sndcdn.com/a-t500x500.jpg', 'https://avatars.yandex.net/get-music-content/1/a/400x400', 'https://i.scdn.co/image/ab67616d0000b273dead'])
      expect(coverCandidates(sizedCover(u, 46))[0]).toBe(coverCandidates(u)[0])
  })

  it('уменьшенной нет (404) — один раз пробуем исходную, второй раз — заглушка', () => {
    const img = { dataset: {} as Record<string, string>, src: 'https://i1.sndcdn.com/a-large.jpg', getAttribute: () => img.src } as unknown as HTMLImageElement
    expect(retryFullCover(img, 'https://i1.sndcdn.com/a-t500x500.jpg')).toBe(true)
    expect(img.src).toBe('https://i1.sndcdn.com/a-t500x500.jpg')
    expect(retryFullCover(img, 'https://i1.sndcdn.com/a-t500x500.jpg')).toBe(false)
    const same = { dataset: {}, src: 'x', getAttribute: () => 'x' } as unknown as HTMLImageElement
    expect(retryFullCover(same, 'x')).toBe(false)
    expect(retryFullCover(same, undefined)).toBe(false)
  })
})
