<script lang="ts">
  import type { Snippet } from 'svelte'
  import { offline } from '../lib/offline.svelte'

  let { url, fallbackUrl, size = 0, lazy = true, children }: {
    url: string | null | undefined; fallbackUrl?: string | null; size?: number; lazy?: boolean; children: Snippet
  } = $props()

  const options = $derived([url, fallbackUrl].flatMap((raw) => {
    const src = offline.src(raw, size)
    return raw && src ? [{ raw, src }] : []
  }))
  const key = $derived(JSON.stringify(options))
  let errors = $state<{ key: string; urls: string[] }>({ key: '', urls: [] })
  const selected = $derived(options.find(({ src }) => errors.key !== key || !errors.urls.includes(src)))

  function fail(currentKey: string, url: string) {
    if (currentKey !== key) return
    errors = { key: currentKey, urls: [...(errors.key === currentKey ? errors.urls : []), url] }
  }
</script>

{#if selected}
  {#key selected.src}
    {@const image = selected}
    {@const attempt = key}
    <img src={offline.src(image.raw, size)} alt="" loading={lazy ? 'lazy' : 'eager'} draggable="false" onerror={() => fail(attempt, image.src)} />
  {/key}
{:else}
  {@render children()}
{/if}

<style>
  img { width: 100%; height: 100%; object-fit: cover; border-radius: inherit; }
</style>
