import { describe, it, expect } from 'vitest'
import { catalogStatus, type CatalogCapability } from './catalog-capabilities'
const blocked: CatalogCapability = { external_link:true, playlist_import:false, search:false, login:false, playback:false, reason:'unavailable' }
describe('catalog capabilities remain separate from audio providers', () => {
  it('iTunes search and album import do not require Apple Music token', () => {
    expect(catalogStatus('apple', {...blocked, itunes:true})).toEqual([
      'catalog::Поиск по каталогу','catalog::Импорт альбомов','catalog::Импорт плейлистов недоступен',
    ])
  })
  it('Deezer only shows capabilities the server explicitly reports', () => {
    expect(catalogStatus('deezer', blocked)).toEqual(['catalog::Поиск по каталогу недоступен','catalog::Импорт плейлистов недоступен'])
    expect(catalogStatus('deezer', {...blocked, search:true, playlist_import:true})).toEqual(['catalog::Поиск по каталогу','catalog::Импорт альбомов','catalog::Импорт плейлистов'])
    expect(catalogStatus('deezer')).toEqual(['catalog::Каталог и импорт'])
  })
  it('VK is never promoted into a working audio provider', () => {
    expect(catalogStatus('vk', {...blocked, search:true, playlist_import:true, login:true, playback:true})).toEqual([
      'catalog::Поддержка ссылок','catalog::Прямой доступ к каталогу недоступен',
    ])
  })
})
