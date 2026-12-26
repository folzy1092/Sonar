<script lang="ts">
  // Схема окна на плитке выбора (NEXT_PROMPT «Этап 0» п. 5): панель вкладок, страница, мини плеер
  // и очередь — где они встанут. Раскладка — lib/window-diagram.ts, здесь только рисунок.
  import { windowDiagram, type DiagramInput, type Rect } from '../../lib/window-diagram'

  let { input, active = false }: { input: DiagramInput; active?: boolean } = $props()
  const d = $derived(windowDiagram(input))
  const place = (r: Rect) => `left:${r.x}%;top:${r.y}%;width:${r.w}%;height:${r.h}%`
</script>

<span class="win" class:active aria-hidden="true">
  <span class="part page" style={place(d.page)}></span>
  {#if d.queue}
    <span class="part queue" style={place(d.queue)}>
      <svg viewBox="0 0 64 40" preserveAspectRatio="none" aria-hidden="true">
        <rect x="5" y="5" width="16" height="4" rx="1" fill="currentColor" />
        {#each [15, 23, 31] as y (y)}
          <rect x="5" y={y} width="5" height="5" rx="1" fill="currentColor" opacity=".8" />
          <rect x="14" y={y + 1} width={y === 23 ? 29 : 41} height="3" rx="1" fill="currentColor" opacity=".7" />
        {/each}
      </svg>
    </span>
  {/if}
  {#if d.mini}<span class="part mini" style={place(d.mini)}></span>{/if}
  <span class="part rail" class:round={d.round} class:notch={d.notch} style={place(d.rail)}></span>
</span>

<style>
  .win {
    position: relative;
    display: block;
    width: 100%;
    aspect-ratio: 16 / 10;
    border-radius: 8px;
    background: var(--surface-0);
    border: 1px solid var(--card-line);
    overflow: hidden;
  }
  .part {
    position: absolute;
    border-radius: 4px;
    transition:
      left var(--normal) var(--ease),
      top var(--normal) var(--ease),
      width var(--normal) var(--ease),
      height var(--normal) var(--ease),
      background-color var(--fast) var(--ease);
  }
  .page {
    background: var(--plate);
  }
  .queue {
    display: grid;
    place-items: stretch;
    border: 1px solid var(--text-3);
    color: var(--text-2);
    background: var(--surface-2);
    z-index: 1;
  }
  .queue svg {
    width: 100%;
    height: 100%;
  }
  .active .queue {
    border-color: var(--accent);
    color: var(--accent);
  }
  .mini {
    z-index: 2;
    border-radius: 999px;
    background: var(--text-3);
  }
  .rail {
    z-index: 2;
    background: var(--text-2);
  }
  /* круглые значки — точечный пунктир вместо полосы */
  .rail.round {
    background: radial-gradient(circle, var(--text-2) 32%, transparent 36%) center / 100% 22% repeat-y;
  }
  .active .rail,
  .active .mini {
    background-color: var(--accent);
  }
  /* «Чёлка»: выемка цветом окна в верхнем крае страницы, в ней — полоска разделов */
  .rail.notch,
  .active .rail.notch {
    background-color: var(--surface-0);
    border-radius: 0 0 6px 6px;
  }
  .rail.notch::after {
    content: '';
    position: absolute;
    inset: 22% 16% 30%;
    border-radius: 999px;
    background: var(--text-2);
    transition: background-color var(--fast) var(--ease);
  }
  .active .rail.notch::after {
    background: var(--accent);
  }
  .active .rail.round {
    background: radial-gradient(circle, var(--accent) 32%, transparent 36%) center / 100% 22% repeat-y;
  }
</style>
