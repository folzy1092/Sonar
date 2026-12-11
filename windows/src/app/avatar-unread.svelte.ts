// Точка на аватаре (Rail и NavCorner): есть непрочитанные ЛС или приглашения в комнату. Гаснет без входа и офлайн.
import { account } from '../lib/account.svelte'
import { offline } from '../lib/offline.svelte'
import { dmLive } from '../lib/dm/dm-live.svelte'
import { roomLive } from '../lib/rooms/room-live.svelte'
import { hasUnread } from './avatar-panel'

export const avatarUnread = {
  get on(): boolean {
    return account.signedIn && !offline.on && hasUnread(dmLive.unread, roomLive.invites.length)
  },
}
