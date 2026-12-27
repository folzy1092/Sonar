import { onSocialChange } from './social-change'
import { friends } from './friends.svelte'
import { dmLive } from './dm/dm-live.svelte'
import { inbox } from './inbox.svelte'
import { roomLive } from './rooms/room-live.svelte'
import { toast } from './toast.svelte'

export function watchSocialChanges() {
  return onSocialChange((peer, local) => {
    toast.dismissPeer(peer)
    dmLive.forgetPeer(peer)
    inbox.forgetPeer(peer)
    roomLive.refreshContact(peer)
    if (!local) {
      friends.reset(null)
      void friends.refresh()
      void friends.loadNow()
    }
  })
}
