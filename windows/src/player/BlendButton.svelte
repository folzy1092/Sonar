<script lang="ts">
  // Кнопка «Сведение» в плеере (docs/BLEND.md §10.1): включить, вид, длина, сколько можно срезать,
  // тональность и карточка «Следующий переход» с «Другой момент» / «К переходу». Включено — кнопка
  // подсвечена, на ней короткое имя вида. Escape возвращает фокус на кнопку, как в SpeedButton.
  import { onMount } from 'svelte'
  import { sourceOf } from './playlist-queue'
  import { boundsFor, watchMenuAnchor } from './anchored-menu'
  import Icon from '../components/Icon.svelte'
  import BlendRate from './BlendRate.svelte'
  import PairFeedback from './blend/PairFeedback.svelte'
  import { pairNotes } from './blend/pair-notes.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import BlendLanes from './BlendLanes.svelte'
  import type { LaneChoice } from './blend/lanes'
  import Ruler from '../components/Ruler.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import SonarSelect from '../components/SonarSelect.svelte'
  import { lang, t } from '../lib/i18n.svelte'
  import { indicator } from '../lib/indicator'
  import { pop, scale, slide } from '../lib/motion'
  import { settings } from '../lib/settings.svelte'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { account } from '../lib/account.svelte'
  import { api } from '../lib/api'
  import { accountKeyOf } from './snapshot'
  import { isRoomContext } from '../lib/rooms/room-context'
  import type { PreviewBinding, PreviewAddress } from './blend/saved-preview'
  import { withAudioFile } from './blend/file-use.svelte'
  import { blendAnalysis, localBytes } from './blend/analyze.svelte'
  import { ListeningSession } from './blend/listen.svelte'
  import { offline } from '../lib/offline.svelte'
  import { blendRatings } from './blend/ratings.svelte'
  import { party } from './blend/party.svelte'
  import { BLEND_LENGTHS, BLEND_TYPES, blendSettings, CUT_MAX_SEC, CUT_RECOMMENDED_SEC, START_BEFORE_DEFAULT_SEC } from './blend/settings'
  import { buttonLabel, cardFor, KIND_TEXT, LENGTH_TEXT, type TimingReason } from './blend/view'
  import { formatTime, player } from './player.svelte'
  import { tempo } from './tempo.svelte'
  import { deepReason, mySubscription, testFreeOn } from '../lib/my-subscription.svelte'
  import { deepLocked } from '../lib/subscription'
  import { toast } from '../lib/toast.svelte'

  async function clearNotes() {
    const shelf = pairNotes.active
    if (!shelf || !await confirm.ask({
      title: t('Очистить уточнения переходов?'),
      text: t('Удалятся уточнения для всех пар этого аккаунта на этом ПК. Оценки видов останутся.'),
      yes: t('Очистить'), no: t('Отмена'), danger: true,
    })) return
    if (shelf.current() && !pairNotes.clear(shelf)) toast.show(t('Не удалось записать уточнение на этом ПК.'))
  }

  const uid = $props.id()
  let open = $state(false)
  let root: HTMLDivElement | undefined = $state()
  let trigger = $state<HTMLButtonElement>()

  /** Сведение отключено дистанционно (lib/remote-flags.svelte.ts): кнопка неактивна, настройка `audio.blend` не трогается. */
  const blendOff = $derived(remoteFlags.off('blend'))
  /** Сведение — Sonar Deep (docs/DEEP.md): без подписки при включённых пределах и в тесте Free тумблер не включить. */
  const blendLocked = $derived(deepLocked(mySubscription()))
  const offNote = $derived(t('Сведение временно отключено. Ваша настройка сохранится.'))
  $effect(() => {
    if (blendOff) open = false
  })
  $effect(() => {
    if (open) void pairNotes.open()
  })
  const on = $derived(player.blendOn)
  const opts = $derived(
    blendSettings({
      type: settings.get('audio.blend_type'),
      length: settings.get('audio.blend_length'),
      cut: settings.get('audio.blend_cut'),
      timing: settings.get('audio.blend_timing'),
      startBefore: settings.get('audio.blend_start_before'),
      tempo: settings.get('audio.blend_tempo'),
      key: settings.get('audio.blend_key'),
    }),
  )
  const label = $derived(buttonLabel(on, opts.type))

  const a = $derived(player.current)
  const b = $derived(player.upNext[0] ?? null)
  const card = $derived.by(() => {
    const next = player.blend.next
    const refA = a?.ref ?? null
    const refB = b?.ref ?? null
    return cardFor({
      on,
      repeatOne: player.repeat === 'one',
      a: refA,
      b: refB,
      stateA: refA ? blendAnalysis.state(refA) : 'none',
      stateB: refB ? blendAnalysis.state(refB) : 'none',
      failed: !!refA && !!refB && player.blend.failedFor(refA, refB),
      next: next && { ...next, from: next.from.ref, to: next.to.ref },
      anA: refA ? (blendAnalysis.peek(refA) ?? null) : null,
      anB: refB ? (blendAnalysis.peek(refB) ?? null) : null,
      rateA: tempo.rate,
    })
  })

  const straight = $derived(a && b ? player.blend.straightReason(a.ref, b.ref) : null)
  const STATE_TEXT: Record<string, string> = {
    idle: 'Ничего не играет',
    repeat: 'Повтор трека: сведение не работает',
    last: 'Последний трек, перехода не будет',
    counting: 'Считаю следующий трек…',
    'no-analysis': 'Нет анализа для сведения',
    'no-plan': 'Не удалось подготовить переход',
    waiting: 'Подбираю момент…',
  }

  const TIMING_TEXT: Record<TimingReason, string> = {
    afterVocal: 'После вокала', beforeFade: 'До затухания', requestedStart: 'По выбранному времени',
  }
  function timeUnit(ms: number, precision = 1) {
    return ms < 1000 && ms > 0 ? t('{ms} мс', {ms: Math.round(ms)}) :
      t('{n} с', {n: (ms / 1000).toLocaleString(lang(), {maximumFractionDigits:precision})})
  }

  type TimingMode = 'auto' | 'startBefore' | 'cutLimit'
  const timingMode = $derived<TimingMode>(opts.timing?.mode ?? 'auto')
  const startSec = $derived(opts.timing?.mode === 'startBefore' ? opts.timing.seconds : START_BEFORE_DEFAULT_SEC)
  let timingOpen = $state(false)
  let more = $state(false)
  const listen = new ListeningSession()
  const available = $derived(open && more && on ? player.blend.previewChoices() : [])
  const address = $derived.by<PreviewAddress | null>(() => {
    if (!available.length || !a || !b || isRoomContext(player.context) ||
        ![a, b].every(track => track.ref.startsWith('local:'))) return null
    const owner = accountKeyOf(account)
    const i = player.order[player.pos], j = player.order[player.pos+1]
    if (!owner || !Number.isInteger(player.entryIds[i]) || !Number.isInteger(player.entryIds[j])) return null
    const occurrence = (index: number) => {
      const row = sourceOf(player.tracks[index])
      return row?.item ? [row.playlist, row.item] as const : null
    }
    return {owner, context:player.context, refs:[a.ref,b.ref], indices:[i,j], entries:[player.entryIds[i],player.entryIds[j]],
      occurrences:[occurrence(i),occurrence(j)]}
  })
  function bindPair(snapshot: PreviewAddress | null, base: LaneChoice): PreviewBinding | undefined {
    if (!snapshot) return
    return {
      address:snapshot,
      current:() => address === snapshot && available[0] === base && !previewHint && player.blend.phase === 'planned',
      read:(ref,signal) => withAudioFile(ref, async () => localBytes(ref,await api.blendSource(ref),signal)),
    }
  }
  let draft = $state.raw<{ address: PreviewAddress | null; base: LaneChoice; choice: LaneChoice | null; invalid: boolean }>()
  const editing = $derived(draft && draft.address === address && draft.base === available[0] ? draft : undefined)
  let bassBase = $state.raw<LaneChoice>()
  const comparingBass = $derived(!!bassBase && bassBase === available[0] && !editing)
  const versions = $derived(comparingBass ? [available[0], {...available[0], balanceBass:true}]
    : editing?.choice ? [editing.base, editing.choice] : editing?.invalid ? [editing.base] : available)
  function toggleBass() {
    listen.stop()
    bassBase = comparingBass ? undefined : available[0]
  }
  function changePreview(choice: LaneChoice | null, invalid: boolean) {
    listen.stop()
    bassBase = undefined
    draft = choice || invalid ? {address, base: available[0], choice, invalid} : undefined
  }
  let cachedPair = $state(false)
  $effect(() => {
    cachedPair = false
    if (!available.length || !a || !b) return
    const refs = [...new Set([a.ref, b.ref].filter(ref => !ref.startsWith('local:')))]
    if (!refs.length) return
    let live = true
    void Promise.all(refs.map(ref => api.blendPreviewSource(ref))).then(results => {
      if (live) cachedPair = results.every(Boolean)
    }).catch(() => { /* Копия недоступна. */ })
    return () => { live = false }
  })
  const previewHint = $derived.by(() => {
    if (!a || !b || ![a, b].every(track => (track.ref.startsWith('local:') || cachedPair) && track.available &&
      offline.allows(track) && track.duration_ms > 0 && track.duration_ms <= 600_000))
      return t('Для сравнения нужны два локальных файла до 10 минут каждый.')
    if (player.playing || player.loading) return t('Поставь плеер на паузу для сравнения.')
    if (!versions.length || !player.previewBus || player.blend.next?.from.ref !== a.ref || player.blend.next?.to.ref !== b.ref)
      return t('Сравнение сейчас недоступно.')
    return ''
  })
  $effect(() => {
    if (!open || !more || !on || previewHint || !versions.length) return
    void address
    // Смена пары, закрытие меню, возобновление плеера или уход с экрана.
    return listen.stop
  })
  // полные названия в списке, на строке — коротко и с числом
  const timingOptions = $derived<{ id: TimingMode; label: string; hint: string }[]>([
    { id: 'auto', label: t('Авто'), hint: t('Сам находит момент после вокала или до затухания') },
    { id: 'startBefore', label: t('Начать за {n} с до конца', { n: startSec }), hint: t('Ровно в заданное время, без подбора') },
    { id: 'cutLimit', label: t('Можно пропустить до {n} с', { n: opts.cutSec }), hint: t('В конце первого и начале второго трека') },
  ])
  const timingShort = $derived(
    timingMode === 'startBefore' ? t('{n} с до конца', { n: startSec }) : timingMode === 'cutLimit' ? t('Пропуск до {n} с', { n: opts.cutSec }) : t('Авто'),
  )
  /** Величина ручного режима: что подписать, границы, куда сбросить и куда записать. */
  const manual = $derived(
    timingMode === 'startBefore'
      ? { name: t('До конца трека'), rec: false, value: startSec, min: 1, reset: START_BEFORE_DEFAULT_SEC,
          set: (v: number) => settings.set('audio.blend_start_before', clampSec(v, 1)) }
      : timingMode === 'cutLimit'
        ? { name: t('Можно срезать'), rec: true, value: opts.cutSec, min: 0, reset: CUT_RECOMMENDED_SEC,
            set: (v: number) => settings.set('audio.blend_cut', clampSec(v, 0)) }
        : null,
  )
  const clampSec = (v: number, min: number) => Math.min(CUT_MAX_SEC, Math.max(min, Math.round(v)))

  let bounds = $state({ down: false, room: 0, width: 340, inset: -8, gap: 10 })
  function place() {
    if (root) bounds = boundsFor(root, 340)
  }
  $effect(() => {
    if (!open || !root) return
    return watchMenuAnchor(root, place)
  })

  function toggle() {
    if (blendOff) return
    if (!open) place()
    open = !open
  }

  function closeKey(e: KeyboardEvent) {
    // Первый Escape обрабатывает вложенный SonarSelect и возвращает фокус на строку.
    if (!open || timingOpen || e.key !== 'Escape' || e.defaultPrevented) return
    if (root?.querySelector('[data-select="blend-feedback"][aria-expanded="true"]')) return
    e.preventDefault()
    e.stopImmediatePropagation()
    open = false
    trigger?.focus({ preventScroll: true })
  }

  /** Выключили в сете — сет кончается, очередь остаётся. */
  function setOn(v: boolean) {
    if (blendOff) return
    if (v && blendLocked) return toast.show(deepReason())
    if (!v && party.active) party.end()
    settings.set('audio.blend', v)
  }

  const setHint = $derived.by(() => {
    if (party.active) return t('«Следующим» ставит твой трек первым. Дальше снова выбирает Sonar.')
    if (deepLocked(mySubscription())) return deepReason()
    if (player.shuffle) return t('Для сета выключи перемешивание.')
    if (player.repeat === 'one') return t('Повтор трека: сведение не работает')
    return party.eligible
      ? t('Sonar подберёт следующий трек из очереди. Текущий доиграет.')
      : t('Запусти плейлист хотя бы с двумя доступными треками.')
  })

  function toTransition() {
    const ms = player.blend.previewAtMs()
    if (ms != null) player.seek(ms)
  }

  onMount(() => {
    const outside = (e: MouseEvent) => {
      if (open && root && !root.contains(e.target as Node)) open = false
    }
    window.addEventListener('mousedown', outside, true)
    return () => window.removeEventListener('mousedown', outside, true)
  })
</script>

<svelte:window onkeydowncapture={closeKey} />

<div class="wrap" bind:this={root}>
  <button
    bind:this={trigger}
    class="blend"
    class:active={on}
    class:open
    disabled={blendOff}
    title={blendOff ? offNote : on ? t('Сведение: {kind}', { kind: t(KIND_TEXT[opts.type].name) }) : t('Сведение')}
    aria-label={blendOff ? offNote : t('Сведение')}
    aria-haspopup="dialog" aria-expanded={open && !blendOff}
    onclick={toggle}
  >
    {#key label}
      <span class="face" class:badge={label !== ''}>
        {#if label}{t(label)}{:else}<Icon name="vinyl" size={17} />{/if}
      </span>
    {/key}
  </button>
  {#if blendRatings.ask && blendRatings.answer === null && !open}
    <i class="ask" aria-hidden="true" transition:scale={{ duration: 200, start: 0.4 }}></i>
  {/if}

  {#if open && !blendOff}
    <div class="pop" class:down={bounds.down} style:max-height="{bounds.room}px" style:width="{bounds.width}px" style:right="{bounds.inset}px" style:--menu-gap="{bounds.gap}px" data-local-menu="blend" role="dialog" aria-label={t('Сведение')} tabindex="0" in:pop={{ y: bounds.down ? -8 : 8 }} out:pop={{ y: bounds.down ? -8 : 8 }}>
      <Switch
        title={t('Сведение')}
        hint={blendLocked
          ? testFreeOn() ? t('Режим тестирования Free: сведение не звучит, настройка сохранится') : t('Сведение — только с Sonar Deep. Настройка сохранится')
          : t('Переход по долям, как у диджея, вместо кроссфейда')}
        {on}
        onchange={setOn}
      />
      <BlendRate />

      <span class="label">{t('Сведение::Вид')}</span>
      <div class="pills kinds" use:indicator={{ key: opts.type, kind: 'pill' }}>
        {#each BLEND_TYPES as k (k)}
          <button class:on={opts.type === k} onclick={() => settings.set('audio.blend_type', k)}>{t(KIND_TEXT[k].name)}</button>
        {/each}
      </div>
      {#key opts.type}<p class="about">{t(KIND_TEXT[opts.type].about)}</p>{/key}

      <span class="label">{t('Длина')}</span>
      <div class="pills lengths" use:indicator={{ key: opts.lengthSec, kind: 'pill' }}>
        {#each BLEND_LENGTHS as l (l)}
          <button class:on={opts.lengthSec === l} onclick={() => settings.set('audio.blend_length', l)}>{t(LENGTH_TEXT[l])}</button>
        {/each}
      </div>

      <div class="timing">
        <SonarSelect
          label={t('Момент перехода')}
          name="timing"
          value={timingMode}
          display={timingShort}
          options={timingOptions}
          bind:open={timingOpen}
          onchange={(mode) => settings.set('audio.blend_timing', mode)}
        />
      </div>
      {#if manual}
        <div class="param" transition:slide={{ duration: 200 }}>
          <div class="param-head">
            <span class="param-name">{manual.name}</span>
            <div class="stepper" role="group" aria-label={manual.name}>
              <button class="sq" aria-label={t('Меньше')} disabled={manual.value <= manual.min} onclick={() => manual.set(manual.value - 1)}>
                <Icon name="minus" size={14} />
              </button>
              {#key manual.value}<span class="val">{t('{n} с', { n: manual.value })}</span>{/key}
              <button class="sq" aria-label={t('Больше')} disabled={manual.value >= CUT_MAX_SEC} onclick={() => manual.set(manual.value + 1)}>
                <Icon name="plus" size={14} />
              </button>
            </div>
          </div>
          <Ruler
            label={manual.name}
            valueText={t('{n} с', { n: manual.value })}
            value={manual.value}
            min={manual.min}
            max={CUT_MAX_SEC}
            step={1}
            reset={manual.reset}
            major={5}
            px={6}
            onchange={(v) => manual.set(v)}
          />
          {#if manual.rec}
            <p class="param-hint">
              <span>{t('В конце первого и начале второго трека')}</span>
              <button class="rec" class:on={manual.value === manual.reset} disabled={manual.value === manual.reset} onclick={() => manual.set(manual.reset)}
                >{t('{n} с, рекомендуется', { n: manual.reset })}</button
              >
            </p>
          {/if}
        </div>
      {/if}
      <Switch
        title={t('Подгонять тональность')}
        hint={t('Сдвигает тон следующего трека на время перехода, если тональности не дружат')}
        on={opts.keyShift}
        onchange={(v) => settings.set('audio.blend_key', v)}
      />

      {#if on}
        <div class="next" transition:slide={{ duration: 260 }}>
          <span class="label">{t('Следующий переход')}</span>
          {#key card.state === 'plan' ? `${card.kind}:${card.outMs}:${card.inMs}` : card.state}
            <div class="card">
              {#if card.state === 'plan'}
                <div class="plan-head">
                  <b>{card.variant === 'ambient' ? t('Длинный переход') : card.variant === 'phrase' ? t('Последняя фраза') : card.variant === 'break' ? t('Пауза и удар') : t(KIND_TEXT[card.kind].name)} · {timeUnit(card.sec * 1000)}</b>
                  <span>{t('момент {rank} из {total}', { rank: card.rank, total: card.total })}</span>
                </div>
                <div class="tracks">
                  <div class="track"><span class="title">{a?.title}</span><span class="time">{formatTime(card.outMs)}–{formatTime(card.endAMs)}</span></div>
                  <div class="track"><span class="title">{b?.title}</span><span class="time">{t('с {time}', { time: formatTime(card.inMs) })}</span></div>
                </div>
                {#if player.blend.next?.feedback}
                  <PairFeedback next feedback={player.blend.next.feedback} />
                {/if}
                <button class="more" aria-expanded={more} aria-controls="{uid}-more" onclick={() => (more = !more)}>
                  {t('Подробнее')}<Icon name="chevronDown" size={14} />
                </button>
                {#if more}
                  <div id="{uid}-more" class="details" transition:slide={{ duration: 200 }}>
                    <p>{[card.sync ? t('бит в бит') : t('Без синхронизации'), card.timingReason && t(TIMING_TEXT[card.timingReason])].filter(Boolean).join(' · ')}</p>
                    <dl class="plan-list">
                      {#if card.overlapMs != null && card.overlapMs > 0}
                        <div><dt>{t('Звучат вместе')}</dt><dd>{timeUnit(card.overlapMs)}</dd></div>
                      {/if}
                      {#if card.cutOutMs > 0}<div><dt>{t('Пропустим в конце первого')}</dt><dd>{timeUnit(card.cutOutMs)}</dd></div>{/if}
                      {#if card.cutInMs > 0}<div><dt>{t('Пропустим в начале второго')}</dt><dd>{timeUnit(card.cutInMs)}</dd></div>{/if}
                      {#if card.tempoA > 0 && card.tempoB > 0}
                        <div><dt>{t('Темп треков')}</dt><dd>{card.tempoA} / {card.tempoB} BPM</dd></div>
                      {/if}
                      {#if card.keyA && card.keyB}
                        <div><dt>{t('Тональности')}</dt><dd>{card.keyA} / {card.keyB}</dd></div>
                      {:else if card.keyA || card.keyB}
                        <div><dt>{t('Тональность «{track}»', { track: (card.keyA ? a : b)?.title ?? '' })}</dt><dd>{card.keyA ?? card.keyB}</dd></div>
                      {/if}
                      {#if card.shift !== 0}
                        <div><dt>{t('Сдвиг тона второго трека')}</dt><dd>{t('{n} пт', { n: card.shift.toLocaleString(lang(), { signDisplay: 'always' }) })}</dd></div>
                      {/if}
                    </dl>
                    <p id="{uid}-preview" role="status">{previewHint || (listen.failed
                      ? t('Не удалось подготовить фрагменты. Проверь длину и доступность файлов.')
                      : listen.loading ? t('считается…') : t('12 с до перехода и 15 с после. Без коррекции высоты тона.'))}</p>
                    {#if !previewHint}
                      {#key address ?? available[0]}
                        <BlendLanes original={available[0]} playing={versions[listen.index]} onchange={changePreview}
                          binding={bindPair(address,available[0])} />
                      {/key}
                      {#if !editing}
                        <button class="btn ghost press" aria-pressed={comparingBass} onclick={toggleBass}>
                          {comparingBass ? t('Вернуться к переходам') : t('Сравнить бас')}
                        </button>
                        {#if comparingBass}
                          <p role="status">{t('Один переход. Коррекция баса звучит только в пробе B.')}</p>
                        {/if}
                      {/if}
                      <div class="acts">
                        {#each versions as version, index (index)}
                          <button class="act press" aria-pressed={listen.index === index} aria-describedby="{uid}-preview"
                            onclick={() => listen.select(index, versions)}>
                            <Icon name={listen.index === index ? 'pause' : 'play'} size={14} />
                            <span>{index ? 'B' : 'A'} · {listen.index === index ? t('Остановить')
                                : comparingBass ? (index ? t('С коррекцией') : t('Как сейчас')) : t(KIND_TEXT[version.plan.kind].name)}
                              <br />{formatTime(version.plan.outMs)} → {formatTime(version.plan.inMs)}</span>
                          </button>
                        {/each}
                      </div>
                    {/if}
                  </div>
                {/if}
              {:else}
                <span class="state">{card.state === 'no-plan' && straight
                  ? straight === 'pause' ? t('Сохраняем паузу в конце трека. Переход без наложения.') : t('Следующий трек не удалось подготовить для сведения. Переход без наложения.')
                  : t(STATE_TEXT[card.state])}</span>
              {/if}
            </div>
          {/key}
          <div class="acts">
            <button class="act press" disabled={card.state !== 'plan' || card.total < 2} onclick={() => player.blend.another()}>
              <Icon name="refresh" size={15} />{t('Другой момент')}
            </button>
            <button class="act press" disabled={card.state !== 'plan'} onclick={toTransition}>
              <Icon name="next" size={15} />{t('К переходу')}
            </button>
          </div>
        </div>
      {/if}
      {#if !isRoomContext(player.context) && (party.active || (a && !player.sharedSessionProtected))}
        <button class="act press party-action" disabled={!party.active && !party.eligible}
          aria-describedby="{uid}-party"
          onclick={() => party.active ? party.end() : party.start()}>
          <Icon name="waveform" size={16} />
          {party.active ? t('Закончить сет') : t('Свести в сет')}
        </button>
        <p id="{uid}-party" class="about">{setHint}</p>
      {/if}
      {#if pairNotes.count}
        <button class="more press" onclick={clearNotes}>{t('Очистить уточнения переходов')}</button>
      {/if}
    </div>
  {/if}
</div>

<style>
  .wrap {
    position: relative;
  }
  /* висит «Как прошлый переход?» — точка, пока не открыли */
  .ask {
    position: absolute;
    top: 2px;
    right: 2px;
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: var(--accent);
    box-shadow: 0 0 0 2px var(--surface-1);
    pointer-events: none;
  }
  .blend {
    display: grid;
    place-items: center;
    min-width: 32px;
    height: 32px;
    padding: 0 6px;
    border-radius: 10px;
    color: var(--text-2);
    transition:
      color var(--normal) var(--ease),
      background var(--normal) var(--ease),
      box-shadow var(--normal) var(--ease);
  }
  .blend:disabled {
    opacity: 0.4;
    cursor: default;
  }
  .blend:hover:not(:disabled),
  .blend.open {
    color: var(--text);
  }
  .blend.active {
    color: var(--text);
    background: color-mix(in srgb, var(--text) 14%, transparent);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--text) 10%, transparent);
  }
  .face {
    display: inline-flex;
    animation: fade 180ms var(--ease);
  }
  .face.badge {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
  }
  @keyframes fade {
    from {
      opacity: 0;
      scale: 0.8;
    }
  }
  .pop {
    position: absolute;
    bottom: calc(100% + var(--menu-gap));
    z-index: 20;
    padding: 6px 14px 14px;
    border-radius: var(--radius-xl);
    background: color-mix(in srgb, var(--surface-1) 92%, var(--tint));
    border: 1px solid var(--border-strong);
    box-shadow: 0 22px 50px -12px rgba(0, 0, 0, 0.7);
    transform-origin: bottom right;
    overflow-y: auto;
    overscroll-behavior: contain;
    scrollbar-width: none;
  }
  .pop::-webkit-scrollbar { display: none; }
  .pop.down {
    top: calc(100% + var(--menu-gap));
    bottom: auto;
    transform-origin: top right;
  }
  /* заголовки групп — тише строк-настроек (Switch — 14/600), чтобы читалась иерархия */
  .label {
    display: block;
    margin: 14px 0 8px;
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
  }
  .pills {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 4px;
  }
  .pills :global(.tab-ind.pill) {
    border-radius: var(--radius-s);
    background: var(--text);
  }
  .pills button {
    min-height: 30px;
    padding: 4px 6px;
    border-radius: var(--radius-s);
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.2;
    color: var(--text-2);
    overflow-wrap: anywhere;
    transition:
      color var(--normal) var(--ease),
      background var(--fast) var(--ease);
  }
  .pills button:hover {
    color: var(--text);
    background: var(--hover);
  }
  .pills button.on {
    background: transparent;
    color: var(--on-text);
  }
  .about {
    margin: 8px 2px 0;
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.4;
    color: var(--text-3);
    animation: fade 180ms var(--ease);
  }
  /* строка выбора — во всю ширину панели, текст на одной линии с названиями переключателей */
  .timing {
    margin: 10px -8px 0;
    --sel-fs: calc(14px * var(--fs, 1));
    --sel-pad: 8px;
    --sel-list-inset: 8px;
  }
  .param {
    display: grid;
    gap: 6px;
    margin-top: 4px;
    padding: 8px 10px 10px;
    border-radius: var(--radius-m);
    background: var(--plate);
  }
  .param-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-2);
  }
  .param-name {
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
  }
  .stepper {
    display: flex;
    align-items: center;
    gap: 2px;
  }
  .sq {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: var(--radius-s);
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .sq:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .sq:active:not(:disabled) {
    background: var(--press);
  }
  .sq:disabled {
    opacity: 0.4;
    cursor: default;
  }
  .val {
    min-width: 44px;
    text-align: center;
    font-size: calc(14px * var(--fs, 1));
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    animation: fade 160ms var(--ease);
  }
  .param-hint {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 2px 8px;
    margin: 0;
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.4;
    color: var(--text-3);
  }
  .rec {
    padding: 0;
    color: var(--text-2);
    text-decoration: underline dotted;
    text-underline-offset: 3px;
    font-size: inherit;
  }
  .rec:hover:not(:disabled) {
    color: var(--text);
  }
  .rec.on {
    color: var(--accent);
    text-decoration: none;
    cursor: default;
  }
  .card {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
    padding: 12px 12px 6px;
    border-radius: var(--radius-m);
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
    font-variant-numeric: tabular-nums;
    animation: fade 200ms var(--ease);
  }
  .card:has(> .state) {
    padding-bottom: 12px;
  }
  .plan-head {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 2px 8px;
  }
  .plan-head b {
    color: var(--text);
    font-size: calc(14px * var(--fs, 1));
    font-weight: 700;
  }
  .plan-head span {
    color: var(--text-3);
  }
  /* треки и их интервалы — главное в карточке; длинные названия переносятся, а не режутся (владелец, 2026-12-12) */
  .tracks {
    display: grid;
    gap: 6px;
  }
  .track {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    align-items: baseline;
    gap: var(--sp-3);
  }
  .title {
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.35;
    color: var(--text);
    overflow-wrap: anywhere;
  }
  .time {
    font-size: calc(13px * var(--fs, 1));
    color: var(--text);
    white-space: nowrap;
  }
  .more {
    display: inline-flex;
    align-items: center;
    justify-self: start;
    gap: 4px;
    min-height: 28px;
    margin: 0 -8px;
    padding: 0 8px;
    border-radius: var(--radius-s);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .more:hover {
    background: var(--hover);
    color: var(--text);
  }
  .more :global(svg) {
    transition: rotate var(--normal) var(--ease);
  }
  .more[aria-expanded='true'] :global(svg) {
    rotate: 180deg;
  }
  .details {
    display: grid;
    gap: 6px;
    padding-bottom: 8px;
  }
  .details p {
    margin: 0;
    color: var(--text-2);
  }
  .plan-list {
    display: grid;
    gap: 5px;
    margin: 0;
  }
  .plan-list div {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 8px;
  }
  .plan-list dt {
    min-width: 0;
    overflow-wrap: anywhere;
  }
  .plan-list dd {
    margin: 0;
    color: var(--text);
    white-space: nowrap;
  }
  .state {
    overflow-wrap: anywhere;
    line-height: 1.35;
  }
  .acts {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 6px;
    margin-top: 8px;
  }
  .act {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    min-height: 32px;
    padding: 4px 8px;
    border-radius: var(--radius-s);
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.2;
    color: var(--text);
    transition:
      background var(--fast) var(--ease),
      opacity var(--normal) var(--ease);
  }
  .party-action { width: 100%; margin-top: var(--sp-3); overflow-wrap: anywhere; }
  .details .act {
    min-width: 0;
    overflow-wrap: anywhere;
  }
  .details .act:only-child {
    grid-column: 1 / -1;
  }
  .act:hover:not(:disabled) {
    background: var(--hover);
  }
  .act:disabled {
    opacity: 0.4;
    cursor: default;
  }
  @media (prefers-reduced-motion: reduce) {
    .face,
    .about,
    .val,
    .card {
      animation: none;
    }
  }
</style>
