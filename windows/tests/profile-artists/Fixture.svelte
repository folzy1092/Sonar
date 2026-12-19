<script lang="ts">
  import { router } from '../../src/app/router.svelte'
  import Search from '../../src/pages/Search.svelte'
  import UserPage from '../../src/pages/UserPage.svelte'
</script>

{#if router.page === 'user'}
  <UserPage />
{:else if router.page === 'search'}
  <Search />
{:else}
  <p>{router.page}: {router.param}</p>
{/if}
