<script lang="ts">
  // Интерфейс → Стиль (STYLE_PROMPT §5): сверху готовые стили и свои сохранённые — карточки с живой
  // миниатюрой (при наведении играет смена трека стиля), ниже «Свой стиль» — по строке на ось.
  // Любая правка оси сразу применяется и делает стиль «Своим»; его можно сохранить под своим именем,
  // переименовать и удалить, или сбросить к ближайшему готовому стилю.
  import Choice from '../../components/settings/Choice.svelte'
  import Select from '../../components/settings/Select.svelte'
  import Divider from '../../components/settings/Divider.svelte'
  import Icon from '../../components/Icon.svelte'
  import Cover from '../../components/Cover.svelte'
  import LoadFx from '../../components/LoadFx.svelte'
  import StylePreview from '../../components/StylePreview.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { theme, PRESETS } from '../../theme/theme.svelte'
  import { FONTS, fontLabel, type FontCategory } from '../../theme/look'
  import { CUSTOM_STYLE_PREFIX, nearestPreset, STYLES, SURFACE_LABELS, UNSAVED, axisKey, type AxisName, type StyleAxes } from '../../theme/style'
  import { trackChange } from '../../lib/track-fx.svelte'
  import { likeFx } from '../../lib/like-fx'
  import { toast } from '../../lib/toast.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { tick, onDestroy } from 'svelte'
  import { reducedMotion } from '../../lib/motion'
  import { player } from '../../player/player.svelte'
  import type { RGB } from '../../theme/palette'

  const current = $derived(theme.activeStyle)
  const customs = $derived(settings.get('appearance.custom_styles'))
  const axes = $derived(theme.axes)
  const previewTrackEffect = $derived(settings.previewChoice('appearance.anim_track'))
  const previewLikeEffect = $derived(settings.previewChoice('appearance.anim_like'))
  // цвет миниатюр — текущей темы (под трек или готовой)
  const accent = $derived<RGB | null>(
    settings.get('appearance.cover_theme') ? theme.accent : (PRESETS.find((p) => p.id === settings.get('appearance.preset'))?.accent ?? null),
  )

  /** Перезапуск миниатюры при наведении: id карточки → счётчик. */
  let plays = $state<Record<string, number>>({})
  const replay = (id: string) => (plays = { ...plays, [id]: (plays[id] ?? 0) + 1 })

  function setAxis<A extends AxisName>(a: A, v: StyleAxes[A]) {
    settings.set(axisKey(a), v as never)
  }

  const allFonts = (['modern', 'bright', 'serif', 'mono', 'system'] as FontCategory[]).flatMap((c) => FONTS[c]).filter((f) => f !== 'default')
  const fontOptions = allFonts.map((f) => ({ id: f, label: fontLabel(f) }))

  const ANIMS = $derived([
    { id: 'classic' as const, label: t('стиль::Классика') },
    { id: 'echo' as const, label: t('Эхо') },
    { id: 'signal' as const, label: t('Сигнал') },
    { id: 'edge' as const, label: t('Грань') },
    { id: 'tactile' as const, label: t('Тактиль') },
    { id: 'monolith' as const, label: t('Монолит') },
  ])

  // ---- сохранить / переименовать ----
  let naming = $state<string | null>(null) // null — не вводим; '' — новый; 'custom:<id>' — переименование
  let name = $state('')
  function startSave() {
    naming = ''
    name = ''
  }
  function startRename(id: string, old: string) {
    naming = id
    name = old
  }
  function commitName() {
    if (naming === null) return
    if (naming === '') {
      theme.saveStyle(name)
      toast.show(t('Стиль сохранён'))
    } else theme.renameStyle(naming, name)
    naming = null
  }
  const base = $derived(nearestPreset(axes))

  // One private preview. No transport command, queue mutation or actual like is issued.
  let preview = $state<HTMLElement>()
  let heart = $state<HTMLSpanElement>()
  let liked = $state(false)
  let demo = $state<number | null>(null)
  let flip = $state(false)
  let generation = 0
  let timers: ReturnType<typeof setTimeout>[] = []
  let previewPulse = $state(0)
  let previewKind = $state<StyleAxes['anim_track']>('classic')
  let demoLook = $state<StyleAxes['loading']>('color')
  const alternate = $derived(player.tracks[player.order[player.pos + 1]] ?? player.tracks[player.order[player.pos - 1]])
  const previewTrack = $derived(flip ? alternate : player.current)
  const previewCover = $derived(previewTrack?.cover_url ?? null)
  function clearDemo() {
    generation++
    timers.forEach(clearTimeout)
    timers = []
    demo = null
  }
  onDestroy(clearDemo)
  type DemoChoice = { [K in 'anim_track' | 'anim_like' | 'loading']: { axis: K; value: StyleAxes[K] } }['anim_track' | 'anim_like' | 'loading']
  async function demonstrate(choice: DemoChoice) {
    clearDemo()
    const ticket = generation
    if (choice.axis === 'anim_track') {
      previewKind = choice.value
      flip = !flip
      previewPulse++
      await tick()
      if (ticket === generation && preview) trackChange(preview, choice.value)
    } else if (choice.axis === 'anim_like') {
      liked = false
      await tick()
      if (ticket !== generation) return
      liked = true
      await tick()
      if (ticket === generation && heart && !likeFx(heart, choice.value) && !reducedMotion()) {
        heart.classList.remove('like-pop')
        void heart.offsetWidth
        heart.classList.add('like-pop')
      }
    } else {
      demoLook = choice.value
      demo = 0
      ;[0.35, 0.6, 0.9, 1, null].forEach((value, i) => timers.push(setTimeout(() => {
        if (ticket === generation) demo = value
      }, (i + 1) * 260)))
    }
  }
  function selectDemo(choice: DemoChoice) {
    setAxis(choice.axis, choice.value)
    void demonstrate(choice)
  }
  const descriptions = {
    classic: 'Мягкое появление', echo: 'Расходящиеся кольца', signal: 'Импульс и волна',
    edge: 'Свет по контуру', tactile: 'Короткая вспышка', monolith: 'Мягкое свечение',
    fade: 'Плавное затухание', pop: 'Лёгкий прыжок',
  } as const
</script>

{#snippet card(id: string, title: string, a: StyleAxes, own: boolean, hint = '')}
  <div class="card" class:on={current === id} role="group" onmouseenter={() => replay(id)}>
    <button class="pick" onclick={() => theme.applyStyle(id)} aria-pressed={current === id}>
      <StylePreview axes={a} {accent} light={theme.light} play={plays[id] ?? 0} />
      <span class="name">{title}</span>
      {#if hint}<span class="hint">{hint}</span>{/if}
    </button>
    {#if own}
      <span class="tools">
        <button title={t('Переименовать')} aria-label={t('Переименовать')} onclick={() => startRename(id, title)}><Icon name="pencil" size={13} /></button>
        <button title={t('Удалить')} aria-label={t('Удалить')} onclick={() => theme.deleteStyle(id)}><Icon name="trash" size={13} /></button>
      </span>
    {/if}
  </div>
{/snippet}

<p class="caption">{t('Готовые стили')}</p>
<div class="cards">
  {#each STYLES as s (s.id)}
    {@render card(s.id, t(s.title), s.axes, false, t(s.hint))}
  {/each}
  {#each customs as c (c.id)}
    {@render card(CUSTOM_STYLE_PREFIX + c.id, c.name, c.axes, true)}
  {/each}
  {#if current === UNSAVED}
    <div class="card on" role="group" onmouseenter={() => replay('now')}>
      <div class="pick">
        <StylePreview {axes} {accent} light={theme.light} play={plays.now ?? 0} />
        <span class="name">{t('Свой, не сохранён')}</span>
      </div>
    </div>
  {/if}
</div>

<div class="actions">
  {#if naming !== null}
    <!-- svelte-ignore a11y_autofocus -->
    <input
      class="name-in"
      placeholder={naming === '' ? t('Название стиля') : t('Новое название')}
      maxlength="40"
      bind:value={name}
      autofocus
      onkeydown={(e) => {
        if (e.key === 'Enter') commitName()
        if (e.key === 'Escape') naming = null
      }}
    />
    <button class="btn primary" onclick={commitName}>{naming === '' ? t('Сохранить') : t('Переименовать')}</button>
    <button class="btn" onclick={() => (naming = null)}>{t('Отмена')}</button>
  {:else}
    <button class="btn primary" onclick={startSave}><Icon name="bookmark" size={14} /> {t('Сохранить как свой стиль')}</button>
    {#if current === UNSAVED}
      <button class="btn" onclick={() => theme.applyStyle(base.id)}><Icon name="refresh" size={14} /> {t('Сбросить к стилю «{name}»', { name: t(base.title) })}</button>
    {/if}
  {/if}
</div>

<Divider />

<p class="caption">{t('Свой стиль: из частей разных стилей')}</p>

<Choice
  title={t('Поверхности')}
  hint={t('Фон, карточки, рамки, тени и блики')}
  wide
  fill
  value={axes.surface}
  options={(Object.keys(SURFACE_LABELS) as StyleAxes['surface'][]).map((s) => ({ id: s, label: t(SURFACE_LABELS[s]) }))}
  onchange={(v) => setAxis('surface', v)}
/>
<Select title={t('Шрифт интерфейса')} hint={t('Обычный текст, кнопки, списки')} value={axes.font} options={fontOptions} onchange={(v) => setAxis('font', v)} />
<Select title={t('Шрифт заголовков')} hint={t('Sonar Mix, названия страниц и разделов')} value={axes.font_display} options={fontOptions} onchange={(v) => setAxis('font_display', v)} />
<Choice
  title={t('Оформление заголовков')}
  hint={t('«Журнал»: капсом, крупно, с номерами разделов')}
  value={axes.title_style}
  options={[
    { id: 'plain' as const, label: t('Обычное') },
    { id: 'editorial' as const, label: t('Журнал') },
  ]}
  onchange={(v) => setAxis('title_style', v)}
/>
<Choice
  title={t('Толщина линий')}
  hint={t('Иконки панели вкладок и кнопок плеера')}
  value={axes.icon_stroke}
  options={[
    { id: 1.5 as const, label: '1.5' },
    { id: 1.75 as const, label: '1.75' },
    { id: 2 as const, label: '2' },
  ]}
  onchange={(v) => setAxis('icon_stroke', v)}
/>
<Choice
  title={t('Скругления')}
  hint={t('Углы карточек, кнопок и обложек')}
  value={settings.get('appearance.corner_radius')}
  options={[
    { id: 'none' as const, label: t('Нет') },
    { id: 'soft' as const, label: t('Малые') },
    { id: 'rounded' as const, label: t('Средние') },
    { id: 'pill' as const, label: t('Большие') },
  ]}
  onchange={(v) => settings.set('appearance.corner_radius', v)}
/>

<div class="live-demo">
  <p class="caption">{t('Предпросмотр анимаций')}</p>
  <div bind:this={preview} class="preview-stick" data-fx-preview><div class="demo-player" data-fx-frame>
    <div class="preview-art" data-fx-cover>
      <Cover url={previewCover} size={48} radius="9px" />
      <LoadFx url={previewCover} demo={demo} {demoLook} />
    </div>
    <div class="preview-text" data-fx-title>
      <b>{previewTrack?.title ?? (flip ? t('Следующий трек') : t('Sonar Mix'))}</b>
      <small>{previewTrack?.artist ?? 'Sonar'}</small>
    </div>
    <span class="demo-heart" bind:this={heart} class:liked><Icon name="heart" size={18} filled={liked} /></span>
    <span class="demo-control" aria-hidden="true"><Icon name="play" size={19} filled /></span>
    <span class="demo-control next" aria-hidden="true"><Icon name="next" size={17} filled /></span>
    {#key previewPulse}
      <span class="preview-leds mini-leds" class:signal={previewKind === 'signal' && previewPulse > 0} data-fx-leds aria-hidden="true">
        {#each [3, 5, 9, 5, 3] as h}<i style:height="{h}px"></i>{/each}
      </span>
    {/key}
  </div></div>
  <p class="preview-note">{t('Выбери вариант ниже — эффект сразу появится здесь. Музыка не изменится.')}</p>
  <Choice title={t('Смена трека')} hint={t(descriptions[previewTrackEffect])} wide fill value={previewTrackEffect} options={[...ANIMS, { id: 'fade' as const, label: t('Плавно') }]} onchange={(v) => selectDemo({ axis: 'anim_track', value: v })} />
  <Choice title={t('Лайк')} hint={t(descriptions[previewLikeEffect])} wide fill value={previewLikeEffect} options={[...ANIMS, { id: 'pop' as const, label: t('Прыжок') }]} onchange={(v) => selectDemo({ axis: 'anim_like', value: v })} />
  <Choice title={t('Загрузка трека')} hint={t('Пока трек грузится: по настоящему прогрессу')} wide fill value={settings.previewChoice('appearance.loading')} options={[{ id: 'color' as const, label: t('Цвет возвращается') }, { id: 'ring' as const, label: t('Круг') }]} onchange={(v) => selectDemo({ axis: 'loading', value: v })} />
</div>
<Choice
  title={t('Выбранный раздел')}
  hint={t('Как отмечен раздел в панели вкладок')}
  wide
  fill
  value={axes.anim_nav}
  options={[
    { id: 'dot' as const, label: t('Заливка') },
    { id: 'capsule' as const, label: t('Капсула') },
    { id: 'plate' as const, label: t('Плашка') },
    { id: 'inset' as const, label: t('Утопленная') },
  ]}
  onchange={(v) => setAxis('anim_nav', v)}
/>
<Choice
  title={t('Прогресс')}
  hint={t('Как нарисован ползунок времени')}
  wide
  fill
  value={axes.progress_look}
  options={[
    { id: 'line' as const, label: t('Линия') },
    { id: 'wave' as const, label: t('Волна') },
    { id: 'groove' as const, label: t('Желобок') },
  ]}
  onchange={(v) => setAxis('progress_look', v)}
/>
<style>
  .caption {
    margin: 4px 0 10px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
  }
  .cards {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 196px), 1fr));
    gap: 10px;
  }
  .card {
    position: relative;
    border-radius: var(--radius-l);
    border: 1.5px solid transparent;
    transition: border-color var(--fast) var(--ease);
  }
  .card.on {
    border-color: var(--accent);
  }
  .pick {
    display: flex;
    flex-direction: column;
    gap: 6px;
    width: 100%;
    padding: 5px;
    text-align: left;
    border-radius: inherit;
    transition: background var(--fast) var(--ease);
  }
  button.pick:hover {
    background: var(--hover);
  }
  .name {
    padding: 0 4px 2px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
  }
  .tools {
    position: absolute;
    right: 8px;
    bottom: 6px;
    display: flex;
    gap: 2px;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .card:hover .tools {
    opacity: 1;
  }
  .tools button {
    display: grid;
    place-items: center;
    width: 24px;
    height: 24px;
    border-radius: 7px;
    color: var(--text-2);
  }
  .tools button:hover {
    background: var(--hover);
    color: var(--text);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    margin: 12px 0 2px;
  }
  .btn {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 32px;
    padding: 0 12px;
    border-radius: var(--radius-m);
    background: var(--surface-2);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    box-shadow: var(--key);
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .btn:hover {
    background: var(--surface-3);
  }
  .btn:active {
    transform: scale(0.97) translateY(var(--key-shift));
  }
  .btn.primary {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .name-in {
    flex: 1 1 160px;
    min-width: 0;
    height: 32px;
    padding: 0 12px;
    border-radius: var(--radius-m);
    border: 1px solid var(--border);
    background: var(--surface-1);
    color: var(--text);
    font: inherit;
  }
  .name-in:focus {
    outline: none;
    border-color: var(--accent);
  }
  .live-demo { margin: 18px 0 12px; }
  .preview-stick { position: sticky; top: 0; z-index: 3; }
  .demo-player {
    position: relative; display: flex; align-items: center; gap: 12px;
    padding: 12px; min-height: 76px; border-radius: var(--radius-l);
    background: var(--mini-bg, var(--surface-1)); border: 1px solid var(--border);
  }
  .preview-art { position: relative; flex: none; overflow: hidden; border-radius: 9px; }
  .preview-text { min-width: 0; flex: 1; display: grid; gap: 4px; }
  .preview-text b, .preview-text small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .preview-text small, .preview-note { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); }
  .preview-note { margin: 8px 0 4px; }
  .demo-heart, .demo-control { display: grid; place-items: center; flex: none; color: var(--text-2); }
  .demo-heart.liked { color: var(--accent); }
  .demo-control { width: 36px; height: 36px; border-radius: 50%; background: var(--accent); color: var(--accent-ink); }
  .demo-control.next { width: 24px; background: transparent; color: var(--text); }
  .preview-leds { position: absolute; bottom: 3px; left: 72px; display: flex; align-items: center; gap: 3px; opacity: 0.65; }
  .preview-leds i { width: 3px; border-radius: 2px; background: var(--accent); }
  .preview-leds.signal i { animation: preview-signal 520ms var(--ease) both; }
  @keyframes preview-signal { from { transform: scaleY(.1); } to { transform: scaleY(1); } }
  @media (prefers-reduced-motion: reduce) { .preview-leds.signal i { animation: none; } }
  .hint {
    display: block;
    margin-top: -2px;
    padding: 0 4px 2px;
    font-size: calc(11px * var(--fs, 1));
    line-height: 1.35;
    color: var(--text-3);
    text-align: left;
  }
</style>
