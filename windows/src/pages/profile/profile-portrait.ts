import { api } from '../../lib/api'
import { account } from '../../lib/account.svelte'
import { offline } from '../../lib/offline.svelte'
import { settings } from '../../lib/settings.svelte'
import { captureLibraryScope, onLibraryScopeChange } from '../../lib/library-scope'
import { ArtistHeaderCache } from './artist-header-cache'

export function portraitOwner() {
  return account.signedIn && account.user?.id ? JSON.stringify([account.server, account.user?.id, account.sessionGeneration]) : ''
}

const cache = new ArtistHeaderCache((ref, local, scope) => api.artistHeader(ref, local, scope))
onLibraryScopeChange(() => cache.clear())

export function portraitRequest() {
  const owner = portraitOwner(), scope = settings.verifiedProfileStamp()
  const generation = captureLibraryScope()
  const current = () => generation() && owner === portraitOwner() && scope === settings.verifiedProfileStamp()
  return {
    current,
    cached: (ref: string) => scope ? cache.get(owner, ref, scope, true, current) : Promise.resolve(null),
    online: (ref: string) => scope ? cache.get(owner, ref, scope, false, () => current() && !offline.on) : Promise.resolve(null),
  }
}
