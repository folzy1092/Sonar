<script lang="ts">
  import { onDestroy, tick } from 'svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { previewKey, savedPreview, type PreviewBinding } from './blend/saved-preview'
  import { openRecipe, shareRecipe, MAX_CODE } from './blend/recipe'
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
  let previous = $state<{ draft: Draft | null; snap: boolean } | null>(null)
  let snap = $state(true)
  let expanded = $state(false)
  let pending = $state(false)
  let message = $state('')
  let stored = $state(false)
  let request: AbortController | undefined
  // При отказе буфера показываем код текущих меток, не затирая введённый рецепт.
  let typed = $state('')
  let generated = $state('')
  const text = $derived(generated || typed)
  function cancel() {
    request?.abort()
    request = undefined
    pending = false
    message = ''
    generated = ''
  }
  let sharing = $state(false)
  let field = $state<HTMLInputElement>()
  function closeRecipe() {
    cancel()
    sharing = false
    typed = ''
  }
  const unbind = onImportScopeChange(closeRecipe)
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
        // Старые пробы записывались линейкой с округлением до четырёх знаков.
        const markers = { start: exact(result.start), end: exact(result.end), swap: exact(result.swap) }
        change(markers, Object.values(markers).every(Number.isInteger))
      }
    } catch {
      if (!op.signal.aborted) message = t('Не удалось открыть пробу.')
    } finally {
      if (request === op) { pending = false; request = undefined }
    }
  }
  async function recipe(copy: boolean) {
    const pair = binding
    if (!pair || pending || !coordinates || (copy && !!draft && !proposed)) return
    const op = new AbortController()
    const fresh = () => !op.signal.aborted && pair.current()
    request = op
    pending = true
    message = ''
    try {
      if (copy) {
        generated = ''
        const code = await shareRecipe(pair, original, coordinates, op.signal)
        if (!fresh()) return
        try {
          await navigator.clipboard.writeText(code)
          if (fresh()) message = t('Скопировано')
        } catch {
          if (!fresh()) return
          generated = code
          pending = false
          message = t('Скопируй выделенный рецепт вручную.')
          await tick()
          if (fresh()) { field?.focus(); field?.select() }
        }
      } else {
        const markers = await openRecipe(text, pair, original, op.signal)
        if (!fresh()) return
        change(markers, Object.values(markers).every(Number.isInteger))
        typed = ''
        message = t('Рецепт применён к пробе B.')
      }
    } catch (error) {
      if (!op.signal.aborted) {
        const reason = error instanceof Error ? error.message : ''
        message = reason === 'missing' ? t('Для рецепта нужны обе записи на этом устройстве.')
          : reason === 'pair' || reason === 'stale' ? t('Запись или переход изменились.')
          : t('Проверь версию рецепта и границы перехода.')
      }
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
  function change(next: Draft | null, nextSnap = snap) {
    cancel()
    previous = { draft, snap }
    draft = next
    snap = nextSnap
    onchange(proposed, !!draft && !proposed)
  }
  function undo() {
    if (previous) change(previous.draft, previous.snap)
  }
  // Шаг линейки 1/64, четыре десятичных знака не сохраняют его точно.
  const exact = (value: number) => Math.round(value * 64) / 64
  function update(key: Marker, value: number) {
    if (!coordinates || !limits) return
    const [lo,hi] = limits[key]
    change({ ...coordinates, [key]: Math.max(lo, Math.min(hi,exact(value))) })
  }
  function toggleSnap(enabled: boolean) {
    if (enabled && draft) change({start:Math.round(draft.start),end:Math.round(draft.end),swap:Math.round(draft.swap)}, true)
    else snap = enabled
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
      <button class="btn ghost press" aria-expanded={expanded} onclick={() => { expanded = !expanded; if (!expanded) closeRecipe() }}>{t('Настроить пробу')}</button>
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
          <button class="btn ghost press" aria-expanded={sharing} onclick={() => sharing ? closeRecipe() : sharing = true}>{t('Рецепт перехода')}</button>
          {#if sharing}
            <small>{t('Нужны те же файлы в том же порядке. В рецепте нет музыки, ссылок и имён.')}</small>
            <div class="line">
              <button class="btn ghost press" disabled={pending || (!!draft && !proposed)} onclick={() => recipe(true)}>{t('Копировать рецепт')}</button>
            </div>
            <label class="code">
              <small>{t('Вставь рецепт')}</small>
              <input bind:this={field} type="text" autocomplete="off" spellcheck="false" value={text} disabled={pending}
                oninput={e => { typed = e.currentTarget.value; generated = ''; message = '' }}
                onkeydown={e => { if (e.key === 'Enter' && text.trim() && text.length <= MAX_CODE) void recipe(false) }} />
            </label>
            {#if text.length > MAX_CODE}<small role="status">{t('Проверь версию рецепта и границы перехода.')}</small>{/if}
            <button class="btn ghost press" disabled={pending || !text.trim() || text.length > MAX_CODE} onclick={() => recipe(false)}>{t('Применить к пробе B')}</button>
          {/if}
          <small role="status">{pending ? t('считается…') : message}</small>
        {/if}
        <div class="line">
          <button class="btn ghost press" disabled={!previous} onclick={undo}>{t('Отмена')}</button>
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
  .code {display:grid;gap:4px;min-width:0}
  .code input {
    min-width:0;width:100%;height:36px;padding:0 12px;border-radius:var(--radius-m);
    border:1px solid var(--border);background:var(--surface-1);color:var(--text);font:inherit;
  }
  .code input:focus {border-color:var(--accent)}
  .plot {display:flex;align-items:stretch;gap:8px}
  .plot div {display:flex;flex-direction:column;justify-content:space-around;color:var(--text-2)}
  svg {display:block;background:var(--surface-2);min-width:0;width:100%;height:88px;border-radius:var(--radius-s)}
  button.btn {min-height:36px;white-space:normal}
</style>
