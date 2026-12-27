<script lang="ts">
  import { router } from '../../src/app/router.svelte'
  import Search from '../../src/pages/Search.svelte'
  import UserPage from '../../src/pages/UserPage.svelte'
  import ProfileArtist from '../../src/pages/profile/ProfileArtist.svelte'
  import type { PublicArtist } from '../../src/lib/public-profile'

  let { offlineSample }: { offlineSample: PublicArtist[] } = $props()
</script>

{#if router.page === 'user'}
  <UserPage />
{:else if router.page === 'search'}
  <Search />
{:else if router.page === 'home'}
  <div data-offline-sample>
    {#each offlineSample as artist (artist.name)}<ProfileArtist {artist} />{/each}
  </div>
{:else}
  <p>{router.page}: {router.param}</p>
{/if}
