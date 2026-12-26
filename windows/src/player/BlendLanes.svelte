<script lang="ts">
  import { onDestroy } from 'svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { previewKey, savedPreview, type PreviewBinding } from './blend/saved-preview'
  import Ruler from '../components/Ruler.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import { t, lang } from '../lib/i18n.svelte'
  import { editor, lanes, type LaneChoice, type Marker } from './blend/lanes'

  interface Props {
    original: LaneChoice
    playing?: LaneChoice
    binding?: PreviewBinding
    onchange: (choice: LaneChoice | null, invalid: boolean) => void
  }

  let { original, playing, binding, onchange }: Props = $props()
  const tools = $derived(editor(original))
  type Draft = Record<Marker, number>
  let draft = $state<Draft | null>(null)
  let previous = $state<Draft | null>(null)
  let snap = $state(true)
  let expanded = $state(false)
  let pending = $state(false)
  let message = $state('')
  let stored = $state(false)
  let request: AbortController | undefined
  function cancel() {
    request?.abort()
    request = undefined
    pending = false
    message = ''
  }
  const unbind = onImportScopeChange(cancel)
  onDestroy(() => { unbind(); cancel() })
  $effect(() => {
    const pair = binding
    if (!expanded || !pair) return
    let active = true
    void previewKey(pair.address).then(key => {
      if (active) stored = !!localStorage.getItem(key)
    }).catch(() => { if (active) message = t('Не удалось открыть пробу.') })
    return () => { active = false; cancel() }
  })
  async function transfer(write: boolean) {
    if (pending || !binding || (write && !draft)) return
    const op = new AbortController()
    request = op
    pending = true
    message = ''
    try {
      const result = await savedPreview(binding, original, op.signal, localStorage, write && draft ? {...draft} : undefined)
      if (op.signal.aborted || !binding?.current()) return
      if (!result) message = t('Запись или переход изменились.')
      else if (write) { stored = true; message = t('Проба сохранена на этом устройстве.') }
      else {
        snap = Object.values(result).every(Number.isInteger)
        request = undefined
        change(result)
      }
    } catch {
      if (!op.signal.aborted) message = t('Не удалось открыть пробу.')
    } finally {
      if (request === op) { pending = false; request = undefined }
    }
  }
  const proposed = $derived(draft && tools ? tools.edit(draft) : null)
  const graph = $derived(lanes(playing ?? proposed ?? original))
  const markers = $derived<Marker[]>(original.plan.kind === 'bass' ? ['start','swap','end'] : ['start','end'])
  const names = { start:'Начало перехода', end:'Конец перехода', swap:'Передача баса' } as const
  const coordinates = $derived(draft ?? tools?.original)
  const limits = $derived(tools && coordinates && tools.bounds(coordinates))
  const time = (ms: number) => t('{n} с', { n:(ms / 1000).toLocaleString(lang(), {maximumFractionDigits:3}) })
  function change(next: Draft | null) {
    cancel()
    previous = draft
    draft = next
    onchange(proposed, !!draft && !proposed)
  }
  function update(key: Marker, value: number) {
    if (!coordinates || !limits) return
    const [lo,hi] = limits[key]
    change({ ...coordinates, [key]: Math.max(lo, Math.min(hi,value)) })
  }
  function toggleSnap(enabled: boolean) {
    snap = enabled
    if (enabled && draft) change({start:Math.round(draft.start),end:Math.round(draft.end),swap:Math.round(draft.swap)})
  }
  function polyline(gain: [number,number][], base: number) {
    return gain.map(([x,y]) => (x*300).toFixed(2) + ',' + (base - Math.min(1,Math.max(0,y))*25).toFixed(2)).join(' ')
  }
</script>

{#if graph}
  <div class="lanes">
    <div class="line"><span>{t('Громкость')} · {time(graph.seconds*1000)}</span>
      {#if graph.swap !== undefined}<span>{t('Передача баса')} · {time(graph.swap*graph.seconds*1000)}</span>{/if}
    </div>
    <div class="plot">
      <div aria-hidden="true"><span>1</span><span>2</span></div>
      <svg viewBox="0 0 300 88" preserveAspectRatio="none" aria-hidden="true">
        {#each graph.bars as x}
          <line x1={x*300} x2={x*300} y1="0" y2="88" stroke="currentColor" opacity=".23" />
        {/each}
        {#each [graph.a,graph.b] as row,i}
          {@const base = 28 + 46*i}
          <polyline points={polyline(row.gain,base)} fill="none" stroke="currentColor" stroke-linejoin="round" stroke-width="2" />
          {#each row.spans as span}
            <rect x={span.left*300} y={base+5} width={(span.right-span.left)*300} height={span.role==='main'?6:3} rx="1.5" fill="var(--accent)" />
          {/each}
        {/each}
        {#if graph.swap !== undefined}
          <line x1={graph.swap*300} x2={graph.swap*300} y1="0" y2="88" stroke="var(--accent)" stroke-width="2" stroke-dasharray="4 3" />
        {/if}
      </svg>
    </div>
    {#each [graph.a,graph.b] as row,i}
      <div class="line"><span>{i+1} · {time(row.offset)} → {time(row.end)}</span>
        <span>{row.timed ? t('Вокал') + ' · ' + row.spans.length : t('Без разметки вокала')}</span></div>
    {/each}
    {#if tools && coordinates && limits}
      <button class="btn ghost press" aria-expanded={expanded} onclick={() => expanded = !expanded}>{t('Настроить пробу')}</button>
      {#if draft && !proposed}<small role="status">{t('Для этих границ не хватает записи.')}</small>{/if}
      {#if expanded}
        <small>{t('Меняется только вариант B. Очередь и настройки сохраняются.')}</small>
        <Switch title={t('Привязка к долям')} on={snap} onchange={toggleSnap} />
        {#each markers as key}
          {@const value = coordinates[key]}
          {@const text = time(tools.ms(value))}
          <div class="line"><span>{t(names[key])}</span><b>{text}</b></div>
          <Ruler label={t(names[key])} valueText={text} {value} min={limits[key][0]} max={limits[key][1]}
            step={snap ? 1 : 1/64} reset={tools.original[key]} major={snap ? 4 : 16}
            px={snap ? 12 : 4} onchange={v=>update(key,v)} />
        {/each}
        {#if binding}
          <div class="line">
            {#if stored}<button class="btn ghost press" disabled={pending} onclick={()=>transfer(false)}>{t('Открыть пробу')}</button>{/if}
            {#if proposed}<button class="btn ghost press" disabled={pending} onclick={()=>transfer(true)}>{t('Сохранить пробу')}</button>{/if}
          </div>
          <small role="status">{pending ? t('считается…') : message}</small>
        {/if}
        <div class="line">
          <button class="btn ghost press" disabled={!draft && !previous} onclick={()=>change(previous)}>{t('Отмена')}</button>
          <button class="btn ghost press" disabled={!draft} onclick={()=>change(null)}>{t('Как было')}</button>
        </div>
      {/if}
    {/if}
  </div>
{/if}

<style>
  .lanes {display:grid;gap:6px;margin-block:8px;min-width:0}
  .line {display:flex;justify-content:space-between;gap:4px 8px;flex-wrap:wrap}
  .line,small {color:var(--text-2);font-size:calc(12px * var(--fs,1));line-height:1.4;font-variant-numeric:tabular-nums}
  .plot {display:flex;align-items:stretch;gap:8px}
  .plot div {display:flex;flex-direction:column;justify-content:space-around;color:var(--text-2)}
  svg {display:block;background:var(--surface-2);min-width:0;width:100%;height:88px;border-radius:var(--radius-s)}
  button.btn {min-height:36px;white-space:normal}
</style>
