<script lang="ts">
  import { EQ_COMMUNITY_MAX_DB } from '../../lib/community-eq'
  let { gains }: { gains: number[] } = $props()
  const points = $derived(gains.map((db, i) => `${4 + i * 12},${16 - db / EQ_COMMUNITY_MAX_DB * 12}`).join(' '))
</script>

<svg viewBox="0 0 140 32" width="140" height="32" aria-hidden="true">
  <path class="zero" d="M4 16h132" />
  <polyline points={points} />
</svg>

<style>
  svg { display: block; max-width: 100%; color: var(--text-2); }
  polyline { fill: none; stroke: currentColor; stroke-width: 1.5; stroke-linejoin: round; stroke-linecap: round; }
  .zero { stroke: currentColor; opacity: .35; stroke-dasharray: 2 3; }
</style>
