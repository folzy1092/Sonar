<script lang="ts">
  // Звук → «Наушники» (docs/PACK_2.md §2): поиск модели в базе AutoEq (сервер), выбранная модель с подписью источника
  // измерений, переключатель «Коррекция», удержание — прослушать без коррекции, график АЧХ коррекции.
  import Group from '../../components/settings/Group.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Icon from '../../components/Icon.svelte'
  import { errorText } from '../../lib/api'
  import { holdPreview } from '../../lib/hold-preview'
  import { t } from '../../lib/i18n.svelte'
  import { pop, slide } from '../../lib/motion'
  import { settings } from '../../lib/settings.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { captionKey, curvePath, logFreqs, responseDb, type HeadphoneHit } from '../../player/headphones'
  import { headphones } from '../../player/headphones.svelte'

  const W = 320
  const H = 96
  const FREQS = logFreqs(96)
  const FORM: Record<string, string> = { 'over-ear': 'Полноразмерные', 'in-ear': 'Внутриканальные', earbud: 'Вкладыши' }

  const profile = $derived(headphones.profile)
  const path = $derived(profile ? curvePath(responseDb(profile, FREQS), W, H) : '')
  let picking = $state(false)
  let query = $state('')
  let hits = $state<HeadphoneHit[]>([])
  let searching = $state(false)
  let error = $state('')
  let choosing = $state<string | null>(null)
  let seq = 0

  // поиск с задержкой: печатаешь — запрос уходит, когда пауза 300 мс
  $effect(() => {
    const q = query.trim()
    error = ''
    if (q.length < 2) {
      hits = []
      searching = false
      return
    }
    const my = ++seq
    searching = true
    const timer = setTimeout(() => {
      headphones
        .search(q)
        .then((r) => my === seq && (hits = r))
        .catch((e) => my === seq && (error = errorText(e)))
        .finally(() => my === seq && (searching = false))
    }, 300)
    return () => clearTimeout(timer)
  })

  async function choose(hit: HeadphoneHit) {
    choosing = hit.id
    error = ''
    try {
      await headphones.choose(hit)
      picking = false
      query = ''
    } catch (e) {
      error = errorText(e)
    } finally {
      choosing = null
    }
  }

  const formText = (f?: string) => (f && FORM[f] ? t(FORM[f]) : '')
</script>

<Group title={t('Наушники')} hint={t('Коррекция под модель наушников из открытой базы AutoEq. Звучит до твоего эквалайзера')}>
  {#if profile && !picking}
    <div class="model" in:pop={{ y: 6 }}>
      <span class="ic"><Icon name="headphones" size={20} /></span>
      <span class="meta">
        <b>{profile.name}</b>
        <small>{t(captionKey, { source: profile.source })}{#if formText(profile.form)} · {formText(profile.form)}{/if}</small>
      </span>
      <button class="link" onclick={() => (picking = true)}>{t('Другая модель')}</button>
      <button class="link" onclick={() => headphones.clear()}>{t('Убрать')}</button>
    </div>
    <svg class="graph" class:off={!headphones.active} viewBox="0 0 {W} {H}" preserveAspectRatio="none" role="img" aria-label={t('АЧХ коррекции')}>
      <line x1="0" y1={H / 2} x2={W} y2={H / 2} />
      <path d={path} />
    </svg>
    <div class="scale" aria-hidden="true"><span>20 {t('Гц')}</span><span>1 {t('кГц')}</span><span>20 {t('кГц')}</span></div>
    <Switch
      title={t('Коррекция')}
      hint={t('Выключена: модель помнится, звук ровный')}
      on={headphones.on}
      onchange={(v) => settings.set('audio.headphones_on', v)}
    />
    <button
      class="hold"
      class:held={headphones.preview}
      disabled={!headphones.on}
      use:holdPreview={{ onhold: () => (headphones.preview = true), onrelease: () => (headphones.preview = false) }}
    >
      {headphones.preview ? t('Сейчас без коррекции') : t('Удержи, чтобы послушать без коррекции')}
    </button>
  {:else}
    <label class="field" in:pop={{ y: 6 }}>
      <span class="text"><b>{t('Модель наушников')}</b><small>{t('Например, «HD 650» или «AirPods Pro»')}</small></span>
      <!-- svelte-ignore a11y_autofocus -->
      <input bind:value={query} placeholder="Sennheiser HD 650" spellcheck="false" autofocus={picking} disabled={offline.on} />
    </label>
    {#if offline.on}
      <p class="note">{t('В офлайне база наушников недоступна')}</p>
    {:else if error}
      <p class="note bad" transition:slide={{ duration: 180 }}>{error}</p>
    {:else if query.trim().length >= 2 && !searching && !hits.length}
      <p class="note" transition:slide={{ duration: 180 }}>{t('Такой модели в AutoEq нет. Попробуй короче, без цвета и года')}</p>
    {/if}
    {#if hits.length}
      <ul class="hits" transition:slide={{ duration: 220 }}>
        {#each hits as h (h.id)}
          <li>
            <button class="hit" disabled={!!choosing} onclick={() => void choose(h)}>
              <b>{h.name}</b>
              <small>{h.source}{#if formText(h.form)} · {formText(h.form)}{/if}</small>
              {#if choosing === h.id}<span class="busy skel" role="status" aria-busy="true" aria-label={t('Загружаю…')}></span>{/if}
            </button>
          </li>
        {/each}
      </ul>
    {/if}
    {#if profile}
      <button class="link back" onclick={() => ((picking = false), (query = ''))}>{t('Оставить «{name}»', { name: profile.name })}</button>
    {/if}
  {/if}
</Group>

<style>
  .model {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2) 0;
  }
  .ic {
    display: grid;
    place-items: center;
    width: var(--ctl-m);
    height: var(--ctl-m);
    border-radius: var(--radius-m);
    background: var(--plate);
    color: var(--text);
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: grid;
  }
  .meta b {
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text);
  }
  .meta small {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .link {
    padding: var(--sp-1) var(--sp-2);
    border-radius: var(--radius-s);
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease);
  }
  .link:hover {
    background: var(--hover);
    color: var(--text);
  }
  .back {
    margin-top: var(--sp-2);
  }
  .graph {
    display: block;
    width: 100%;
    height: 96px;
    margin-top: var(--sp-2);
    border-radius: var(--radius-m);
    background: var(--plate);
  }
  .graph line {
    stroke: var(--border);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .graph path {
    fill: none;
    stroke: var(--accent);
    stroke-width: 2;
    vector-effect: non-scaling-stroke;
    transition:
      d var(--dur-3) var(--ease-out),
      opacity var(--dur-2) var(--ease);
  }
  .graph.off path {
    opacity: 0.35;
  }
  .scale {
    display: flex;
    justify-content: space-between;
    margin: var(--sp-1) 0 var(--sp-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .hold {
    width: 100%;
    height: var(--ctl-m);
    margin-top: var(--sp-2);
    border-radius: 999px;
    background: var(--hover);
    color: var(--text);
    font-weight: 600;
    user-select: none;
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .hold.held {
    background: var(--press);
    transform: scale(0.98);
  }
  .hold:disabled {
    opacity: 0.5;
  }
  .field {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--sp-2) var(--sp-4);
    padding: var(--sp-2) 0;
  }
  .field > .text {
    flex: 999 1 13rem;
    display: grid;
  }
  .field > .text b {
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .field > .text small {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .field > input {
    flex: 1 0 14rem;
    min-width: 0;
    height: 34px;
    padding: 0 var(--sp-3);
    border-radius: var(--radius-m);
    border: 1px solid var(--border);
    background: var(--surface-1);
    color: var(--text);
    font: inherit;
    transition: border-color var(--fast) var(--ease);
  }
  .field > input:focus {
    outline: none;
    border-color: var(--border-strong);
  }
  .note {
    margin: var(--sp-1) 0;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .note.bad {
    color: var(--danger);
  }
  .hits {
    list-style: none;
    margin: var(--sp-1) 0 0;
    padding: 0;
    max-height: 320px;
    overflow-y: auto;
  }
  .hit {
    position: relative;
    display: grid;
    width: 100%;
    padding: var(--sp-2) var(--sp-3);
    border-radius: var(--radius-s);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .hit:hover:not(:disabled) {
    background: var(--hover);
  }
  .hit b {
    font-weight: 600;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text);
  }
  .hit small {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .busy {
    position: absolute;
    right: var(--sp-3);
    top: 50%;
    transform: translateY(-50%);
    width: 56px;
    height: 10px;
    border-radius: 999px;
  }
  @media (prefers-reduced-motion: reduce) {
    .graph path,
    .hold {
      transition: none;
    }
  }
</style>
