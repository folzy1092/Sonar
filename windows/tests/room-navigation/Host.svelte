<script lang="ts">
  import { router } from '../../src/app/router.svelte'
  import CommunityPage from '../../src/pages/CommunityPage.svelte'
  import SocialPage from '../../src/pages/SocialPage.svelte'
  import ConfirmDialog from '../../src/app/ConfirmDialog.svelte'
</script>
<ConfirmDialog />
<main>
  {#if router.page === 'community'}
    <CommunityPage />
  {:else if router.page === 'social'}
    <SocialPage />
  {:else}
    {router.key}
  {/if}
</main>
<style>
  main { height: 100vh; overflow: auto; padding: 32px; }
</style>
