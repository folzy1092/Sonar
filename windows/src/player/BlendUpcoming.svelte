<script lang="ts">
  // Только прогноз настоящего планировщика. Кнопки работают с тем же будущим планом и деком.
  import Icon from '../components/Icon.svelte'
  import { lang, t } from '../lib/i18n.svelte'
  import { blendAnalysis } from './blend/analyze.svelte'
  import { MIN_TRACK_MS } from './blend/controller.svelte'
  import { KIND_TEXT } from './blend/view'
  import { formatTime, player } from './player.svelte'

  const scope = $derived(player.blendPlanScope)
  const a = $derived(player.current)
  const b = $derived(player.nextTrackPreview)
  const plan = $derived.by(() => {
    const next = player.blend.next
    return next && scope && next.manualScope === scope && next.from.ref === a?.ref &&
      next.to.ref === b?.ref && player.blend.phase === 'planned' ? next : null
  })
  // Реальная позиция движется и без нового snapshot. После границы преролла действия исчезают.
  const available = $derived.by(() => {
    void player.positionMs
    return plan && scope ? { another: player.blend.canAnother(plan, scope),
      preview: player.blend.previewAtMs(plan, scope) !== null } : { another: false, preview: false }
  })
  const straight = $derived(a && b ? player.blend.straightReason(a.ref, b.ref) : null)
  const hint = $derived.by(() => {
    if (!a) return t('Ничего не играет')
    if (player.repeat === 'one') return t('Повтор трека: сведение не работает')
    if (!b) return t('Последний трек, перехода не будет')
    if (player.transitioning) return t('Трек уже участвует в переходе.')
    if (straight === 'pause') return t('Сохраняем паузу в конце трека. Переход без наложения.')
    if (straight === 'output') return t('Следующий трек не удалось подготовить для сведения. Переход без наложения.')
    if (player.blend.failedFor(a.ref, b.ref) ||
        (!player.loading && player.durationMs > 0 && player.durationMs < MIN_TRACK_MS)) return t('Не удалось подготовить переход')
    if (blendAnalysis.state(a.ref) === 'failed' || blendAnalysis.state(b.ref) === 'failed') return t('Нет анализа для сведения')
    if (blendAnalysis.state(a.ref) !== 'ready' || blendAnalysis.state(b.ref) !== 'ready') return t('Считаю следующий трек…')
    return t('Подбираю момент…')
  })

  function seconds(ms: number) {
    return t('{n} с', { n: (ms / 1000).toLocaleString(lang(), { maximumFractionDigits: 1 }) })
  }
</script>

<div class="card" data-blend-upcoming>
  <span class="label">{t('Следующий переход')}</span>
  {#if plan}
    {@const expected = plan}
    {@const expectedScope = scope!}
    <b class="plan">{t(KIND_TEXT[plan.plan.kind].name)} · {plan.plan.sync ? t('бит в бит') : t('без бита')}
      · {seconds(plan.durationMs)}{#if plan.rank > 0 && plan.total > 0} · {t('момент {rank} из {total}', { rank: plan.rank, total: plan.total })}{/if}</b>
    <div class="track"><span>{plan.from.title}</span><small>{formatTime(plan.plan.outMs)}–{formatTime(plan.plan.endAMs)}</small></div>
    <div class="track"><span>{plan.to.title}</span><small>{t('с {time}', { time: formatTime(plan.plan.inMs) })}</small></div>
    {#if plan.overlapMs > 0}<div class="detail">{t('Звучат вместе')}: {seconds(plan.overlapMs)}</div>{/if}
    {#if plan.plan.tempoA > 0 && plan.plan.tempoB > 0}
      <small>{t('Темп треков')}: {Math.round(plan.plan.tempoA)} / {Math.round(plan.plan.tempoB)} BPM</small>
    {/if}
    <div class="actions">
      <button class="press" disabled={!available.another} onclick={() => player.anotherBlendMoment(expected, expectedScope)}>
        <Icon name="refresh" size={14} />{t('Другой момент')}
      </button>
      <button class="press" disabled={!available.preview} onclick={() => player.seekBlendPreview(expected, expectedScope)}>
        <Icon name="next" size={14} />{t('К переходу')}
      </button>
    </div>
    {#if !available.another && available.preview}<small>{t('Других подходящих моментов впереди нет.')}</small>{/if}
    {#if !available.preview}<small>{t('Момент больше нельзя изменить.')}</small>{/if}
  {:else}
    <span class="state" role="status">{hint}</span>
  {/if}
</div>

<style>
  .card {
    min-width: 0;
    display: grid;
    gap: var(--sp-2);
    border-radius: var(--radius-m);
    padding: var(--sp-3);
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text);
  }
  .label, small, .state { color: var(--text-2); }
  .plan { overflow-wrap: anywhere; line-height: 1.35; }
  .track { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 2px var(--sp-2); }
  .track span { min-width: 0; overflow-wrap: anywhere; }
  .track small { flex: none; font-variant-numeric: tabular-nums; }
  small { font-size: inherit; }
  .detail { color: var(--text); }
  .actions { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--sp-2); }
  .actions button {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 5px;
    min-height: 34px;
    padding: 5px 6px;
    border-radius: var(--radius-s);
    background: var(--surface-3);
    color: var(--text);
    font-size: inherit;
    font-weight: 600;
    overflow-wrap: anywhere;
    line-height: 1.2;
    transition: background var(--fast) var(--ease);
  }
  .actions button:disabled { opacity: .46; cursor: default; }
  .actions button:hover:not(:disabled) { background: var(--hover); }
  .actions button :global(svg) { flex-shrink: 0; }
</style>
