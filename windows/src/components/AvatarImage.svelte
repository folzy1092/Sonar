<script lang="ts">
  import type { Snippet } from 'svelte'
  import { offline } from '../lib/offline.svelte'

  let { url, fallbackUrl, size = 0, lazy = true, retry = 0, onPrimaryFailure, children }: {
    url: string | null | undefined; fallbackUrl?: string | null; size?: number; lazy?: boolean; retry?: number; onPrimaryFailure?: (raw: string) => void; children: Snippet
  } = $props()

  const options = $derived([url, fallbackUrl].flatMap((raw, index) => {
    const src = offline.src(raw, size)
    return raw && src ? [{ raw, src, primary: index === 0 }] : []
  }))
  const key = $derived(JSON.stringify([options, retry]))
  let errors = $state<{ key: string; urls: string[] }>({ key: '', urls: [] })
  const selected = $derived(options.find(({ src }) => errors.key !== key || !errors.urls.includes(src)))

  function fail(currentKey: string, src: string, raw: string, primary: boolean) {
    if (currentKey !== key) return
    errors = { key: currentKey, urls: [...(errors.key === currentKey ? errors.urls : []), src] }
    if (primary) onPrimaryFailure?.(raw)
  }
</script>

{#if selected}
  {#key retry + ":" + selected.src}
    {@const image = selected}
    {@const attempt = key}
    <img src={offline.src(image.raw, size)} alt="" loading={lazy ? 'lazy' : 'eager'} draggable="false" data-avatar-source={image.primary ? 'primary' : 'fallback'} onerror={() => fail(attempt, image.src, image.raw, image.primary)} />
  {/key}
{:else}
  {@render children()}
{/if}

<style>
  img { width: 100%; height: 100%; object-fit: cover; border-radius: inherit; }
</style>
