// Local WebView storage by server/account. No audio controller, no settings/sync commands.
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { serverApi } from './server-api'
import {
  communityEqItemPath, communityEqName, communityEqPath, communityEqStorageKey, mergeCommunityEq,
  parseCommunityEqCopy, parseCommunityEqPage, parseCommunityEqPreset, parseCommunityEqSaved, validCommunityEqGains,
  type CommunityEqCopy, type CommunityEqDraft,
} from './community-eq'

export const communityEqOwner = () => account.signedIn ? communityEqStorageKey(account.server, account.user?.id ?? '') : null

/** При смене сессии даже A → B → A старый ответ не относится к открытому каталогу. */
export function communityEqTicket(): string | null {
  const owner = communityEqOwner()
  return owner && !offline.on ? JSON.stringify([owner, account.sessionGeneration]) : null
}

class CommunityEqLibrary {
  private revision = $state(0)
  saved = $derived.by(() => {
    void this.revision
    const key = communityEqOwner()
    return key ? this.read(key) : []
  })

  private read(key: string) {
    try { return parseCommunityEqSaved(localStorage.getItem(key)) } catch { return [] }
  }

  private write(key: string, copies: CommunityEqCopy[]): boolean {
    try {
      localStorage.setItem(key, JSON.stringify(copies))
      this.revision++
      return true
    } catch { return false }
  }

  add(item: CommunityEqCopy, ticket: string): boolean {
    const key = communityEqOwner()
    const copy = parseCommunityEqCopy(item)
    if (!key || !copy || communityEqTicket() !== ticket) return false
    const copies = this.read(key)
    return copies.some((p) => p.id === copy.id) || this.write(key, mergeCommunityEq([copy], copies))
  }

  remove(id: string): boolean {
    const key = communityEqOwner()
    if (!key) return false
    const copies = this.read(key)
    return this.write(key, copies.filter((p) => p.id !== id))
  }
}

export const communityEqLibrary = new CommunityEqLibrary()

export const communityEqTransport = {
  async list(before?: string) {
    const page = parseCommunityEqPage(await serverApi<unknown>('GET', communityEqPath(before)))
    if (!page || (!!before && page.next_before === before)) throw new Error('bad_eq_preset_page')
    return page
  },
  async publish(draft: CommunityEqDraft) {
    const name = communityEqName(draft.name)
    if (!name || !validCommunityEqGains(draft.gains)) throw new Error('bad_eq_preset')
    const result = parseCommunityEqPreset(await serverApi<unknown>('POST', 'community/eq-presets', { name, gains: [...draft.gains] }))
    if (!result?.is_mine) throw new Error('bad_eq_preset')
    return result
  },
  async unpublish(id: string) {
    await serverApi('DELETE', communityEqItemPath(id))
  },
}
