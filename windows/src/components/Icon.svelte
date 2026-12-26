<script lang="ts">
  // Иконка интерфейса. Основной набор — MingCute (мягкие скруглённые формы, контур и
  // заливка одной формы), `filled` — заливка. Чего в MingCute нет (бренды, «повтор выкл») —
  // контур Tabler из icons.ts. `stroke` — толщина только для Tabler. Вид «Классика» (поверхность `classic`) —
  // свои значки прототипа `design/classic/icons` (`classic-icons.ts`), линия — `appearance.icon_stroke`.
  import { icons, type IconName } from './icons'
  import { mingcute } from './mingcute'
  import { classicIcons } from './classic-icons'
  import { settings } from '../lib/settings.svelte'

  interface Props {
    name: IconName
    size?: number
    stroke?: number
    filled?: boolean
  }

  let { name, size = 20, stroke = 2, filled = false }: Props = $props()
  const mc = $derived(mingcute[name])
  // у «Классики» нет залитой пары (👎) — нажатое состояние рисует MingCute, иначе его не отличить от ненажатого
  const cl = $derived.by(() => {
    const c = settings.get('appearance.surface') === 'classic' ? classicIcons[name] : undefined
    return c && (!filled || c.fill) ? c : undefined
  })
</script>

{#if name === 'deep'}
  <svg class="i-deep" width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
    {#each icons.deep as d}<path {d} />{/each}
  </svg>
{:else if cl}
  <svg
    class="i-{name} classic-icon"
    width={size}
    height={size}
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width={settings.get('appearance.icon_stroke')}
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true">{@html filled && cl.fill ? cl.fill : cl.line}</svg>
{:else if mc}
  <svg class="i-{name}" width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">{@html filled ? mc.fill : mc.line}</svg>
{:else}
  <svg
    class="i-{name}"
    width={size}
    height={size}
    viewBox="0 0 24 24"
    fill={filled ? 'currentColor' : 'none'}
    stroke="currentColor"
    stroke-width={stroke}
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    {#each icons[name] as d}
      <path {d} />
    {/each}
  </svg>
{/if}

<style>
  svg {
    display: block;
    flex-shrink: 0;
  }
</style>
