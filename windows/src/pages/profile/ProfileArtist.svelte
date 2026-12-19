<script lang="ts">
  import Icon from '../../components/Icon.svelte'
  import AvatarImage from '../../components/AvatarImage.svelte'
  import { router } from '../../app/router.svelte'
  import { search } from '../../app/search.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { tn } from '../../lib/i18n.svelte'
  import { profileArtistRef } from './artist-card'
  import type { PublicArtist } from '../../lib/public-profile'

  let { artist, small = false, showPlays = false }: { artist: PublicArtist; small?: boolean; showPlays?: boolean } = $props()
  const ref = $derived(profileArtistRef(artist.ref))
  const name = $derived(artist.name.trim())

  function open() {
    if (ref) router.go('artist', ref)
    else if (!offline.on && name) {
      search.forArtist(name)
      router.go('search')
    }
  }
</script>

<button class="artist" class:small type="button" title={artist.name} disabled={!ref && (offline.on || !name)} onclick={open}>
  <span class="art">
    <AvatarImage url={artist.avatar_url} fallbackUrl={artist.cover_url} size={small ? 48 : 104}>
      <Icon name="user" size={small ? 22 : 26} />
    </AvatarImage>
  </span>
  <b>{artist.name}</b>
  {#if showPlays}<small>{artist.plays} {tn(artist.plays, ['прослушивание', 'прослушивания', 'прослушиваний'])}</small>{/if}
</button>

<style>
  .artist { display: flex; flex-direction: column; align-items: center; gap: 4px; width: 116px; text-align: center; }
  .artist.small { width: 72px; }
  .artist:disabled { cursor: default; }
  .art {
    display: grid; place-items: center; width: 104px; height: 104px; margin-bottom: 4px;
    border-radius: 50%; overflow: hidden; background: var(--surface-3); color: var(--text-3);
    transition: transform var(--normal) var(--ease);
  }
  .small .art { width: 52px; height: 52px; }
  .artist:hover:not(:disabled) .art { transform: translateY(-2px); }
  b { max-width: 100%; font-size: calc(13px * var(--fs, 1)); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  small { font-size: calc(12px * var(--fs, 1)); color: var(--text-3); }
</style>
