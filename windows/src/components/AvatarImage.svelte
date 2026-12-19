<script lang="ts">
  import type { Snippet } from 'svelte'
  import { offline } from '../lib/offline.svelte'

  let { url, fallbackUrl, size = 0, lazy = true, children }: {
    url: string | null | undefined; fallbackUrl?: string | null; size?: number; lazy?: boolean; children: Snippet
  } = $props()

  const options = $derived([offline.src(url, size), offline.src(fallbackUrl, size)])
  const key = $derived(JSON.stringify(options))
  let errors = $state<{ key: string; urls: string[] }>({ key: '', urls: [] })
  const src = $derived(options.find((u) => !!u && (errors.key !== key || !errors.urls.includes(u))))

  function fail(currentKey: string, url: string) {
    if (currentKey !== key) return
    errors = { key: currentKey, urls: [...(errors.key === currentKey ? errors.urls : []), url] }
  }
</script>

{#if src}
  {#key src}
    {@const image = src}
    {@const attempt = key}
    <img src={image} alt="" loading={lazy ? 'lazy' : 'eager'} draggable="false" onerror={() => fail(attempt, image)} />
  {/key}
{:else}
  {@render children()}
{/if}

<style>
  img { width: 100%; height: 100%; object-fit: cover; border-radius: inherit; }
</style>
