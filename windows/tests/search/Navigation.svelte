<script lang="ts">
  import Search from '../../src/pages/Search.svelte'
  import SearchBar from '../../src/app/SearchBar.svelte'
  import { router } from '../../src/app/router.svelte'

  let scroll: HTMLDivElement
  $effect(() => {
    router.key
    scroll.scrollTo({ top: 0 })
  })
</script>

{#if router.page === 'search'}<SearchBar />{/if}
<div class="scroll" style="height:70vh;overflow:auto" bind:this={scroll}>
  {#key router.key}
    {#if router.page === 'search'}
      <Search />
    {:else}
      <button onclick={() => router.back()}>Назад</button>
    {/if}
  {/key}
</div>
