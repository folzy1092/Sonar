import { parseCatalogPlaylistJson } from './apple-playlist-file'
import { describe, expect, it } from 'vitest'
import { catalogExternalLink, sameCatalogSource, appleCollectionUrl, blockedCatalogInput, isCatalogInput } from './catalog-external'
import { isCollectionLink } from './import'

describe('official external links are actions, never streams or connected accounts', () => {
  it.each([
    ['https://www.deezer.com/fr-fr/album/42?utm=abc#title','Deezer','https://www.deezer.com/album/42'],
    ['https://deezer.com/playlist/410','Deezer','https://www.deezer.com/playlist/410'],
    ['https://deezer.com/track/1','Deezer','https://www.deezer.com/track/1'],
    ['https://m.vk.com/music/track/-1_2','ВК Музыка','https://vk.com/audio-1_2'],
    ['https://vk.com/music/album/-3_45','ВК Музыка','https://vk.com/music/album/-3_45'],
    ['https://www.vk.com/music/playlist/44_55','ВК Музыка','https://vk.com/music/playlist/44_55'],
    ['https://vk.com/music?z=audio_playlist-6_78','ВК Музыка','https://vk.com/music/playlist/-6_78'],
    ['https://music.apple.com/gb/album/sample/123?i=456&l=de','Apple Music','https://music.apple.com/gb/album/sample/123?i=456'],
    ['https://music.apple.com/de/song/example/111','Apple Music','https://music.apple.com/de/song/example/111'],
  ])('%s opens only the canonical product page', (raw,service,url) => expect(catalogExternalLink(raw)).toEqual({service,url}))
  it.each([
    'https://deezer.page.link/example','https://deezer.com.evil.invalid/playlist/3','https://user@deezer.com/track/1',
    'https://deezer.com:443/track/4','http://deezer.com/album/3','https://deezer.com/track/0',
    'https://deezer.com/album/9223372036854775808', 'https://deezer.com/album/1/../2',
    'https://vk.cc/example','https://music.vk.com/audio-1_2','https://vk.com/music/playlist/1_2_key',
    'https://vk.com/music/playlist/1_2?access_key=hidden','https://vk.com/music?z=audio_playlist1_2&extra=1',
    'https://vk.com/music/album/0_3','https://vk.com/audio1_2#private', 'file:///local/playlist/1',
    'https://music.apple.com/gb/album/sample/123?i=4&i=5','https://music.apple.com/gb/song/%2e%2e/123',
    'https://music.apple.com/gb/album/sample/123?l=de','https://music.apple.com/gb/playlist/sample/pl.123',
  ])('%s is never handed to an external opener', raw => expect(catalogExternalLink(raw)).toBeNull())
  it('distinguishes an Apple song on an album page from a collection', () => {
    expect(isCollectionLink('https://music.apple.com/gb/album/sample/123?i=456')).toBe(false)
    expect(isCollectionLink('https://music.apple.com/gb/album/sample/123?l=de')).toBe(true)
  })
})

it('recognizes a prior Apple slug without conflating storefront, type or ID',()=>{
  const current='https://music.apple.com/gb/playlist/-/pl.12'
  expect(sameCatalogSource(current,'https://music.apple.com/gb/playlist/my-old-slug/pl.12')).toBe(true)
  expect(sameCatalogSource(current,'https://music.apple.com/us/playlist/my-old-slug/pl.12')).toBe(false)
  expect(sameCatalogSource(current,'https://music.apple.com/gb/playlist/-/pl.13')).toBe(false)
  expect(sameCatalogSource('scpl:3','scpl:4')).toBe(false)
})

// Unknown/private candidate URLs must not become text queries or import drafts.
it.each([
  'MUSIC.APPLE.COM/us/album/fixture/123?access_token=SYNTHETIC',
  'https://music.apple.com/us/album/fixture/123#credential=SYNTHETIC',
  'https://music.apple.com/us/album/bad title/123',
  'https://music.apple.com@fixture.invalid/us/album/fixture/123',
  'https://geo.music.apple.com/redirect/example',
  'https://itunes.apple.com/redirect/example',
  'https://deezer.com/album/123?%61ccess_token=SYNTHETIC',
  'https://link.deezer.com/example',
  'https://music.vk.com/audio1_2',
  'https://vk.com/music/playlist/1_2_PRIVATE',
  'VK.COM/music/playlist/1_2?access_key=PRIVATE',
])('blocks %s from search/import pathways', raw => {
  expect(isCatalogInput(raw)).toBe(true)
  expect(blockedCatalogInput(raw)).toBe(true)
  expect(catalogExternalLink(raw)).toBeNull()
  expect(appleCollectionUrl(raw)).toBeNull()
})
it('canonicalizes only valid public Apple collections; ordinary text remains searchable', () => {
  expect(appleCollectionUrl('MUSIC.APPLE.COM/US/album/sample/123?l=de#title')).toBe('https://music.apple.com/us/album/sample/123')
  expect(blockedCatalogInput('https://music.apple.com/us/album/sample/123?l=de')).toBe(false)
  expect(isCatalogInput('deezering with Apple Music')).toBe(false)
})

it.each([
  ['vk', '-12_34'],
  ['deezer', '1234'],
])('preserves local %s occurrences without accepting audio fields', (provider, id) => {
  const song = { id, title: 'Song', artist: 'Artist', url: 'https://example.invalid/audio' }
  const bytes = new TextEncoder().encode(JSON.stringify({ provider, title: 'List', tracks: [song, song] }))
  const [list] = parseCatalogPlaylistJson(bytes)
  expect(list.provider).toBe(provider)
  const ref = 'catalog:' + provider + '-file:' + id
  expect(list.rows.map(row => row?.ref)).toEqual([ref, ref])
  expect(list.rows.every(row => row?.url === null && !row.available)).toBe(true)
})
