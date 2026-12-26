<script lang="ts">
  import SocialPage from '../../src/pages/SocialPage.svelte'
  import CommunityPage from '../../src/pages/CommunityPage.svelte'
  import ConfirmDialog from '../../src/app/ConfirmDialog.svelte'
  import { router } from '../../src/app/router.svelte'
</script>

{#key router.key}
  {#if router.page === 'social'}
    <SocialPage />
  {:else if router.page === 'community'}
    <CommunityPage />
  {:else}
    <p id="outside">{router.key}</p>
  {/if}
{/key}
<ConfirmDialog />
