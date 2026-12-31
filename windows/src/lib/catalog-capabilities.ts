// Metadata capability handling is separate from the account/stream provider registry.
export type CatalogProvider = 'apple' | 'deezer' | 'vk'
export interface CatalogCapability {
  itunes?: boolean
  external_link: boolean
  playlist_import: boolean
  search: boolean
  login: boolean
  playback: boolean
  reason: string | null
}
export interface CatalogCapabilities { providers: Partial<Record<CatalogProvider, CatalogCapability>> }

export function catalogStatus(provider: CatalogProvider, capabilities?: CatalogCapability): readonly string[] {
  if (provider === 'vk') return ['catalog::Поддержка ссылок', 'catalog::Прямой доступ к каталогу недоступен']
  if (!capabilities) return ['catalog::Каталог и импорт']
  const canSearch = provider === 'apple' ? capabilities.itunes === true : capabilities.search === true
  return [
    canSearch ? 'catalog::Поиск по каталогу' : 'catalog::Поиск по каталогу недоступен',
    (provider === 'apple' && capabilities.itunes === true) || (provider === 'deezer' && capabilities.playlist_import === true) ? 'catalog::Импорт альбомов' : null,
    capabilities.playlist_import === true ? 'catalog::Импорт плейлистов' : 'catalog::Импорт плейлистов недоступен',
  ].filter((line): line is string => line !== null)
}
