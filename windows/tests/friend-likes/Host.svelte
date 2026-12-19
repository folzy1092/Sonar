<script lang="ts">
  import FriendLikesPage from '../../src/pages/FriendLikesPage.svelte'
  import ProfileView from '../../src/pages/profile/ProfileView.svelte'
  import { router } from '../../src/app/router.svelte'
  import type { PublicProfile } from '../../src/lib/public-profile'

  const profile: PublicProfile = {
    username: 'anya', display_name: 'Аня', number: null, avatar_url: null, created_at: null,
    now_playing: null, stats: null, top_artists: [], playlists: [], playlist_count: 0,
    likes: { count: 3, tracks: [{ref: 'sc:old', title: 'Preview only', artist: 'Example', duration_ms: 20, cover_url: null}] },
  }
</script>

{#key router.key}
  {#if router.page === 'friend-likes'}
    <FriendLikesPage />
  {:else}
    <ProfileView {profile} loading={false} />
  {/if}
{/key}
