<script lang="ts">
  // Аватар слушателя кружком: картинка (через offline.src) или первая буква имени на плашке.
  import AvatarImage from './AvatarImage.svelte'

  let { url, name, size = 32 }: { url: string | null | undefined; name: string; size?: number } = $props()
</script>

<span class="face" style:--s="{size}px" aria-hidden="true">
  <AvatarImage {url} {size}>{[...(name.trim() || '?')][0]?.toUpperCase()}</AvatarImage>
</span>

<style>
  .face {
    flex: none;
    display: grid;
    place-items: center;
    width: var(--s);
    height: var(--s);
    border-radius: 50%;
    overflow: hidden;
    background: var(--plate);
    color: var(--text-2);
    font-size: calc(var(--s) * 0.42);
    font-weight: 700;
  }
</style>
