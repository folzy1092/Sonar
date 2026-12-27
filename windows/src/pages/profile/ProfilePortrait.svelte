<script lang="ts">
  import AvatarImage from '../../components/AvatarImage.svelte'
  import Icon from '../../components/Icon.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { onDestroy, untrack } from 'svelte'
  import type { PublicArtist } from '../../lib/public-profile'
  import { matchingPortrait, portraitUrl, profileArtistVerifiedRef } from './artist-card'
  import { portraitRequest } from './profile-portrait'

  let { artist, size }: { artist: PublicArtist; size: number } = $props()
  const ref = $derived(profileArtistVerifiedRef(artist))
  const provided = $derived(ref ? portraitUrl(artist.avatar_url) : null)
  let recovered = $state<string | null>(null)
  let retry = $state(0)
  let retryClaimed = false
  let alive = true
  const image = $derived(recovered ?? provided)
  onDestroy(() => { alive = false })

  // If the server has no portrait, check only the exact cached header, then the narrow online source.
  $effect(() => {
    const online = !offline.on
    settings.verifiedProfileStamp()
    const id = ref
    if (!id || provided || untrack(() => recovered)) return
    const request = portraitRequest()
    let current = true
    void (async () => {
      let url = matchingPortrait(artist, await request.cached(id))
      if (current && !url && online && !offline.on)
        url = matchingPortrait(artist, await request.online(id))
      if (current && alive && request.current() && url && !untrack(() => recovered)) recovered = url
    })()
    return () => { current = false }
  })

  // HTML image errors do not expose HTTP status. One recovery attempt only, no URL guessing or
  // query-string cache busters. A ready portrait never gets replaced by another tile's failure.
  async function failed(raw: string) {
    if (!ref || retryClaimed || raw !== image) return
    const id = ref, request = portraitRequest(), online = !offline.on
    retryClaimed = true
    let found = matchingPortrait(artist, await request.cached(id))
    if (!alive || !request.current() || raw !== image) return
    if ((!found || found === raw) && online && !offline.on)
      found = matchingPortrait(artist, await request.online(id))
    if (!alive || !request.current() || raw !== image) return
    if ((!found || found === raw) && (!online || offline.on)) {
      // Off-line read may find another cached portrait; otherwise no redundant image attempt.
      retryClaimed = false
      return
    }
    recovered = found ?? raw
    retry++
  }
</script>

<AvatarImage url={image} fallbackUrl={artist.cover_url} {size} {retry} onPrimaryFailure={failed}>
  <Icon name="user" size={size <= 48 ? 22 : 26} />
</AvatarImage>
