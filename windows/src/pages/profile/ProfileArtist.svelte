<script lang="ts">
  import ProfilePortrait from './ProfilePortrait.svelte'
  import { portraitOwner } from './profile-portrait'
  import { router } from '../../app/router.svelte'
  import { search } from '../../app/search.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { tn } from '../../lib/i18n.svelte'
  import { profileArtistTarget } from './artist-card'
  import type { PublicArtist } from '../../lib/public-profile'

  let { artist, small = false, showPlays = false }: { artist: PublicArtist; small?: boolean; showPlays?: boolean } = $props()
  const target = $derived(profileArtistTarget(artist, offline.on))

  function open() {
    if (target?.page === 'artist') router.go('artist', target.ref)
    else if (target?.page === 'search') {
      search.forArtist(target.name)
      router.go('search')
    }
  }
</script>

<button class="artist" class:small type="button" title={artist.name} disabled={!target} onclick={open}>
  <span class="art">
    {#key JSON.stringify([portraitOwner(), artist.ref, artist.ref_verified, artist.name, artist.avatar_url, artist.cover_url])}
      <ProfilePortrait {artist} size={small ? 48 : 104} />
    {/key}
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
