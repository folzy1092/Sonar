// These are verified *link formats*, not connected accounts or streaming sources.
// Rebuild links from validated IDs. Opening belongs to an explicit user gesture.
export type CatalogExternal = { service: 'Deezer' | 'ВК Музыка' | 'Apple Music'; url: string }
const ID = '[1-9][0-9]{0,18}'
const pair = new RegExp('^(-?' + ID + ')_(' + ID + ')$')
const max = '9223372036854775807'
const validId = (id: string) => {
  const part = id.startsWith('-') ? id.slice(1) : id
  return part.length < max.length || (part.length === max.length && part <= max)
}

/** Treat malformed and private links as link input, not a catalog search query. The
 * original text is not used as a history entry or sent to a different provider. */
export function isCatalogInput(raw:string):boolean {
  return /(?:^|[\s/@])(?:www\.|m\.)?(?:music\.apple\.com|geo\.music\.apple\.com|itunes\.apple\.com|deezer\.com|deezer\.page\.link|link\.deezer\.com|music\.vk\.com|vk\.com|vk\.ru|vk\.cc)(?=[\s/:?#@]|$)/i.test(raw.trim())
}
function privateParams(query:string|undefined, fragment:string|undefined):boolean {
  const secret = /(?:token|secret|password|credential|signature|session|access.?key|auth|oauth)/i
  return [query,fragment].some(raw => [...new URLSearchParams(raw).keys()].some(key => secret.test(key)))
}
const appleHttps = (raw:string) => /^music\.apple\.com\//i.test(raw.trim()) ? 'https://'+raw.trim() : raw.trim()

export function catalogExternalLink(raw: string): CatalogExternal | null {
  const s = appleHttps(raw)
  if (!s || s.length > 2048 || /[\s\u0000-\u001f\u007f<>"'`\\]/.test(s)) return null
  // Match the literal authority and path. URL normalisation must not silently accept
  // credentials, explicit ports, dot-segments, encoded separators or redirects.
  const a = /^https:\/\/music\.apple\.com\/([a-z]{2})\/(album|song|artist)\/([^/?#]+)\/([0-9]{1,24})\/?(?:\?([^#]*))?(?:#(.*))?$/i.exec(s)
  if (a && !privateParams(a[5],a[6])) {
    // One song selected on its album page is not the whole album. Strip all tracking.
    const params = new URLSearchParams(a[5]), ids = params.getAll('i')
    if (a[2].toLowerCase() !== 'album' || (ids.length === 1 && /^[0-9]{1,24}$/.test(ids[0]))) {
      let slug: string
      try { slug = decodeURIComponent(a[3]) } catch { return null }
      if (!slug || slug === '.' || slug === '..' || /[/?#\\\u0000-\u001f\u007f]/.test(slug)) return null
      const base = 'https://music.apple.com/' + a[1].toLowerCase() + '/' + a[2].toLowerCase() + '/' + encodeURIComponent(slug) + '/' + a[4]
      return {service:'Apple Music', url:base + (a[2].toLowerCase() === 'album' ? '?i=' + ids[0] : '')}
    }
  }
  const d = /^https:\/\/(?:www\.)?deezer\.com\/(?:[a-z]{2}(?:-[a-z]{2})?\/)?(track|album|artist|playlist)\/([1-9][0-9]{0,18})\/?(?:[?#][\x21-\x7e]*)?$/i.exec(s)
  if (d && validId(d[2]) && !privateParams(new URL(s).search.slice(1),new URL(s).hash.slice(1))) return { service: 'Deezer', url: 'https://www.deezer.com/' + d[1].toLowerCase() + '/' + d[2] }
  const v = /^https:\/\/(?:(?:www|m)\.)?vk\.com(\/[^#]*)$/i.exec(s)
  if (!v || s.length > 400) return null
  const p = v[1]
  const path = /^\/music\/(playlist|album|track)\/([^/?]+)\/?$/.exec(p)
  const audio = /^\/audio([^/?]+)\/?$/.exec(p)
  const old = /^\/(?:music|(?:id|club|public|audios)-?[1-9][0-9]{0,18})?\/?\?z=audio_playlist([^&#?]+)$/.exec(p)
  const kind = path?.[1] ?? (old ? 'playlist' : 'track')
  const ids = pair.exec(path?.[2] ?? audio?.[1] ?? old?.[1] ?? '')
  if (!ids || !validId(ids[1]) || !validId(ids[2])) return null
  return { service: 'ВК Музыка', url: 'https://vk.com/' + (kind === 'track' ? 'audio' : 'music/' + kind + '/') + ids[0] }
}

/** An album/playlist on Apple's exact official host. Only canonicalized URLs may reach the external opener. */
export function appleCollectionUrl(raw:string):string|null {
  const match=/^https:\/\/music\.apple\.com\/([a-z]{2})\/(album|playlist|song)\/([^/?#]+)\/([^/?#]+)\/?(?:\?([^#]*))?(?:#(.*))?$/i.exec(appleHttps(raw))
  if(!match || raw.length>2048 || /[\u0000-\u0020\u007f\\]/.test(raw))return null
  const [,store,k,slug,id,query,fragment]=match, kind=k.toLowerCase()
  if(!(kind==='playlist'?/^pl\.[A-Za-z0-9_.-]{1,160}$/:/^[0-9]{1,24}$/).test(id) || new URLSearchParams(query).has('i') || privateParams(query,fragment)) return null
  let label:string
  try {label=decodeURIComponent(slug)}catch{return null}
  if(!label || label==='.' || label==='..' || /[/?#\\\u0000-\u001f\u007f]/.test(label))return null
  return 'https://music.apple.com/'+store.toLowerCase()+'/'+kind+'/'+encodeURIComponent(label)+'/'+id
}

export function blockedCatalogInput(raw:string):boolean {
  return raw==='catalog:unsupported' || (isCatalogInput(raw) && !catalogExternalLink(raw) && !appleCollectionUrl(raw))
}

/** Match a pre-existing, localized Apple import draft without looking up tracks or touching files. */
export function sameCatalogSource(a: string, b: string): boolean {
  if (a === b) return true
  const identity = (raw:string) => {
    const m=/^https:\/\/music\.apple\.com\/([a-z]{2})\/(album|playlist|song)\/[^/?#]+\/([^/?#]+)\/?$/.exec(raw)
    if (!m || !(m[2] === 'playlist' ? /^pl\.[A-Za-z0-9_.-]{1,160}$/ : /^[0-9]{1,24}$/).test(m[3])) return null
    return m[1] + '/' + m[2] + '/' + m[3]
  }
  const key=identity(a)
  return key !== null && key === identity(b)
}
