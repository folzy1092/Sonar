<script lang="ts">
  // Шторка сет-билдера (docs/PACK_2.md §1, player/blend/set-builder.svelte.ts): кривая энергии, прогресс
  // анализа, порядок с темпом и тональностью у каждой строки, «гладкий / есть скачки» и действия.
  // Закрывается кликом мимо, Esc или «Отмена» — как окно подтверждения.
  import SetVersions from './SetVersions.svelte'
  import { tick } from 'svelte'
  import { fade } from 'svelte/transition'
  import SetEnergyEditor from './SetEnergyEditor.svelte'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import { offline } from '../lib/offline.svelte'
  import { bytesText } from '../lib/downloads-core'
  import { t, tn } from '../lib/i18n.svelte'
  import { indicator } from '../lib/indicator'
  import { cascade } from '../lib/cascade'
  import { pop } from '../lib/motion'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { deepReason, mySubscription } from '../lib/my-subscription.svelte'
  import { deepLocked } from '../lib/subscription'
  import { camelotName } from '../player/blend/camelot'
  import { SET_CURVES } from '../player/blend/set-builder'
  import { SET_LENGTHS } from '../player/blend/set-builder-time'
  import { formatTime, player } from '../player/player.svelte'
  import { tracksText } from '../lib/format'
  import { CURVE_TEXT, SET_MAX, setBuilder } from '../player/blend/set-builder.svelte'

  const open = $derived(setBuilder.open)
  const result = $derived(setBuilder.result)
  const timed = $derived(setBuilder.timed)
  const locked = $derived(setBuilder.validating || setBuilder.busy)
  const enabled = $derived(!!result?.rows.length && !locked && !setBuilder.checking)
  const report = $derived(setBuilder.report)
  const missing = $derived(report?.missing[0])
  const unavailable = $derived(offline.on && (!report || report.ready < report.total))
  const offlineBytes = $derived(!report?.bytes ? t('{n} МБ', { n: 0 }) : bytesText(report.bytes))
  const over = $derived(timed?.nextMs ? timed.nextMs - setBuilder.minutes * 60_000 : null)
  const clock = (ms: number) => formatTime(Math.round(Math.abs(ms) / 1000) * 1000)
  const signed = (ms: number) => (ms < 0 ? '−' : '+') + clock(ms)
  /** Сведение отключено дистанционно (lib/remote-flags.svelte.ts): «Играть со сведением» неактивна. */
  const blendOff = $derived(remoteFlags.off('blend'))
  const blendLocked = $derived(deepLocked(mySubscription()))
  const blendNote = $props.id()
  const offlineNote = blendNote + '-offline'
  const pct = $derived(setBuilder.total ? (setBuilder.done / setBuilder.total) * 100 : 0)

  const summary = $derived.by(() => {
    if (!result) return ''
    if (result.analyzed === 0) return t('Анализа нет ни у одного трека, порядок как был')
    if (result.jumps === 0) return t('Гладкий сет')
    const n = result.jumps
    return t('Есть скачки: {n} {word}', { n, word: tn(n, ['переход', 'перехода', 'переходов']) })
  })

  function movePin(e: KeyboardEvent & { currentTarget: HTMLButtonElement }) {
    const { currentTarget: button, key } = e
    if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(key)) return
    const buttons = Array.from(button.closest('ol')!.querySelectorAll<HTMLButtonElement>('.pin'))
    const pos = buttons.indexOf(button)
    const index = key === 'Home' ? 0 : key === 'End' ? buttons.length - 1 : pos + (key === 'ArrowUp' ? -1 : 1)
    e.preventDefault()
    e.stopPropagation()
    buttons[index]?.focus({ preventScroll: true })
    buttons[index]?.closest('li')?.scrollIntoView({ block: 'nearest' })
  }

  let historyFor = $state.raw<typeof open>(null)
  let versionsButton: HTMLButtonElement | undefined = $state()
  const history = $derived(!!open && open === historyFor)
  function back() {
    historyFor = null
    void tick().then(() => versionsButton?.focus())
  }

  function onKey(e: KeyboardEvent) {
    if (open && e.key === 'Escape') {
      e.stopPropagation()
      if (history) back()
      else setBuilder.close()
    }
  }
</script>

<svelte:window onkeydowncapture={onKey} />

{#if open}
  <div class="back" transition:fade={{ duration: 200 }} onclick={() => setBuilder.close()} role="presentation"></div>
  <div class="wrap" role="presentation">
    <div class="sheet" role="dialog" aria-modal="true" aria-labelledby="set-title" in:pop={{ y: 14, scale: 0.97, duration: 260 }} out:pop={{ y: 8 }}>
      <header>
        <h2 id="set-title">{history ? t('Версии сета') : t('Сет · {name}', { name: open.name })}</h2>
        {#if !history}
          <button class="btn ghost versions" bind:this={versionsButton} disabled={!enabled} onclick={() => historyFor = open}>
            <Icon name="history" size={15}/>{t('Версии сета')}
          </button>
        {/if}
        <button class="close" aria-label={t('Отмена')} title={t('Отмена')} onclick={() => setBuilder.close()}><Icon name="x" size={16} /></button>
      </header>

      {#if history}
        <div class="rows versions-list"><SetVersions {back}/></div>
      {:else}
      {#if setBuilder.cut > 0}
        <p class="cut">{t('В сет берутся первые {max} треков, ещё {count} не вошли', { max: SET_MAX, count: setBuilder.cut })}</p>
      {/if}
      {#if setBuilder.excluded}
        <p class="cut">{t('За лимитом этого плейлиста')} · {setBuilder.excluded}</p>
      {/if}
      <div class="control">
        <span class="label">{t('Длина сета')}</span>
        <div class="pills" role="group" aria-label={t('Длина сета')} use:indicator={{ key: setBuilder.minutes, kind: 'pill' }}>
          {#each SET_LENGTHS as m (m)}
            <button disabled={setBuilder.validating} class:on={setBuilder.minutes === m} aria-pressed={setBuilder.minutes === m}
              onclick={() => setBuilder.select(m)}>{m ? t('{m} мин', { m }) : t('Весь список')}</button>
          {/each}
        </div>
      </div>
      <div class="control energy" class:editing={setBuilder.editingEnergy}>
        <div class="energy-title">
          <span class="label">{t('Кривая энергии')}</span>
          {#if result?.analyzed || setBuilder.editingEnergy || setBuilder.energy}
            <button class="btn ghost energy-mode" disabled={setBuilder.validating}
              aria-expanded={setBuilder.editingEnergy} onclick={() => setBuilder.editingEnergy = !setBuilder.editingEnergy}>
              {#if setBuilder.editingEnergy}
                {t('Пресеты')}
              {:else}
                <Icon name="pencil" size={14} />{setBuilder.energy ? t('Вручную') : t('Изменить')}
              {/if}
            </button>
          {/if}
        </div>
        {#if setBuilder.editingEnergy}
          <SetEnergyEditor />
        {:else}
          <div class="pills" role="group" aria-label={t('Кривая энергии')} use:indicator={{ key: setBuilder.energy ?? setBuilder.curve, kind: 'pill' }}>
            {#each SET_CURVES as c (c)}
              {@const selected = !setBuilder.energy && setBuilder.curve === c}
              <button disabled={setBuilder.validating} class:on={selected} aria-pressed={selected}
                onclick={() => setBuilder.preset(c)}>{t(CURVE_TEXT[c])}</button>
            {/each}
          </div>
        {/if}
      </div>

      {#if setBuilder.analyzing}
        <div class="progress" in:fade={{ duration: 160 }}>
          <span>{t('Анализирую {done} из {total}', { done: setBuilder.done, total: setBuilder.total })}</span>
          <div class="bar"><i style:width="{pct}%"></i></div>
          <small>{t('Темп, тональность и энергия считаются один раз и запоминаются')}</small>
        </div>
      {:else if setBuilder.failed}
        <p class="summary" role="status">{t('Не удалось узнать скорость треков. Выбери длительность ещё раз.')}</p>
      {:else if timed && !timed.rows.length}
        <p class="summary" role="status">{timed.nextMs
          ? t('Самый короткий трек длится {time}. Выбери сет подлиннее.', { time: clock(timed.nextMs) })
          : t('Нет доступных треков с известной длительностью.')}</p>
      {:else if result}
        {#if setBuilder.busy}
          <p class="summary" role="status">{t('Считаю длительность…')}</p>
        {:else if timed}
          <div class="time" role="status">
            <b>≈ {clock(timed.durationMs)} · {tracksText(timed.rows.length)} ·
              {t('Осталось {time}', { time: clock(timed.remainingMs) })}</b>
            <small>{t('Внахлёст {time}', { time: clock(timed.overlapMs) })} ·
              {t('Срезы {time}', { time: clock(timed.skippedMs) })}
              {#if Math.abs(timed.tempoMs) >= 500}
                · {t('Темп {time}', { time: signed(timed.tempoMs) })}
              {/if}
              · {t('Без переходов {time}', { time: clock(timed.dryMs) + ' (' + signed(timed.dryMs - timed.durationMs) + ')' })}</small>
            {#if over !== null && over > 0 && timed.nextMs}
              <small>{t('Ещё один трек даст {time}, на {extra} дольше цели.', { time: clock(timed.nextMs), extra: clock(over) })}</small>
            {/if}
            {#if timed.fallbacks}<small>{t('Запасных переходов: {n}', { n: timed.fallbacks })}</small>{/if}
            {#if timed.unknown}<small>{t('Пропущено без длительности: {n}', { n: timed.unknown })}</small>{/if}
            {#if player.shuffle || player.repeat !== 'off'}<small>{t('Расчёт для одного прохода по порядку. Проверь перемешивание и повтор.')}</small>{/if}
          </div>
        {/if}
        <div class="build">
          <span class="summary" class:rough={result.jumps > 0}>
            {summary}{#if setBuilder.pins.size} · {t('Закреплено {n}', { n: setBuilder.pins.size })}{/if}
          </span>
          <button class="btn ghost check-files" disabled={!enabled} aria-busy={setBuilder.checking}
            onclick={() => void setBuilder.checkFiles(true)}>
            <Icon name={report && !missing ? 'check' : 'cloudDown'} size={15} />
            {t('Проверить офлайн')}
          </button>
          {#if setBuilder.canRebuild}
            <button class="btn ghost rebuild" disabled={locked} onclick={() => setBuilder.rebuild()}>
              <Icon name="refresh" size={15} />{t('Пересобрать')}
            </button>
          {/if}
        </div>

        {#if setBuilder.checking || report || setBuilder.swap || unavailable}
          <div id={offlineNote} class="availability" role="status">
            <div class="status-lines">
              {#if setBuilder.checking}
                <span>{t('Проверяю…')}</span>
              {:else if report}
                <span>{t('Офлайн: {ready} из {total} · {size}', { ready: report.ready, total: report.total, size: offlineBytes })}
                  · {t('С анализом: {count} из {total}', { count: report.analyzed, total: report.total })}</span>
                {#if missing}
                  <span>{t('Нет на устройстве: {title}', { title: missing.track.title })}</span>
                  {#if report.offer}
                    <b>{t('Вместо него: {title}', { title: report.offer.track.title })}</b>
                  {:else if report.missing.length === 1 && !setBuilder.swap}
                    <span>{setBuilder.pins.has(missing.slot) ? t('Сначала открепи этот трек.') : t('На устройстве нет подходящей замены.')}</span>
                  {/if}
                {/if}
              {:else if unavailable}
                <span>{t('Недоступно в офлайне')}</span>
              {/if}
              {#if setBuilder.swap}
                <b>{t('Вместо него: {title}', { title: setBuilder.swap.track.title })}</b>
                {#if setBuilder.pins.has(setBuilder.swap.slot)}<span>{t('Сначала открепи этот трек.')}</span>{/if}
              {/if}
            </div>
            {#if setBuilder.swap}
              <button class="btn ghost undo-change" disabled={!enabled || setBuilder.pins.has(setBuilder.swap.slot)}
                onclick={() => void setBuilder.changeFile(true)}>{t('Вернуть')}</button>
            {:else if report?.offer}
              <button class="btn ghost replace" disabled={!enabled} onclick={() => void setBuilder.changeFile()}>{t('Заменить')}</button>
            {/if}
          </div>
        {/if}
        {#if setBuilder.notice}<p class="summary" role="status">{setBuilder.notice}</p>{/if}
        <ol class="rows" use:cascade={setBuilder.curve}>
          {#each setBuilder.rows as row, i (row.slot)}
            {@const pinned = setBuilder.pins.has(row.slot)}
            {@const label = pinned
              ? t('Открепить «{title}» с места {n}', { title: row.track.title, n: i + 1 })
              : t('Закрепить «{title}» на месте {n}', { title: row.track.title, n: i + 1 })}
            <li class:pinned class:jump={row.jump} class:dim={!row.analyzed}>
              <span class="n">{i + 1}</span>
              <Cover url={row.track.cover_url} size={40} />
              <span class="meta">
                <b title={row.track.title}>{row.track.title}</b>
                <small title={row.track.artist}>{row.track.artist}</small>
              </span>
              {#if row.analyzed}
                <span class="tag" title={t('Темп')}>{Math.round(row.bpm ?? 0)}</span>
                <span class="tag key" title={t('Тональность')}>{camelotName(row.key)}</span>
              {:else}
                <span class="tag none">{t('без анализа')}</span>
              {/if}
              {#if row.jump}<span class="warn" title={t('Скачок по темпу или тональности')} aria-label={t('Скачок по темпу или тональности')}></span>{/if}
              <button class="pin" title={label} aria-label={label} aria-pressed={pinned}
                disabled={locked} onkeydown={movePin} onclick={() => setBuilder.toggle(row.slot)}>
                <Icon name="pin" size={18} filled={pinned} />
              </button>
            </li>
          {/each}
        </ol>
      {:else}
        <p class="summary" role="status">{t('Считаю длительность…')}</p>
      {/if}

      {#if blendOff}
        <p id={blendNote} class="cut">{t('Сведение временно отключено. Ваша настройка сохранится.')}</p>
      {:else if blendLocked}
        <p id={blendNote} class="cut lock"><Icon name="lock" size={14} />{deepReason()}</p>
      {:else if setBuilder.shuffled}
        <p id={blendNote} class="summary" role="status">{t('Чтобы сохранить места, выключи перемешивание.')}</p>
      {/if}
      <footer>
        <button class="btn ghost" onclick={() => setBuilder.close()}>{t('Отмена')}</button>
        <button class="btn ghost" disabled={!enabled} onclick={() => void setBuilder.save()}>
          <Icon name="addCircle" size={16} />{t('В мои плейлисты')}
        </button>
        <button class="btn main" disabled={!enabled || blendOff || blendLocked || setBuilder.shuffled || unavailable}
          aria-describedby={blendOff || blendLocked || setBuilder.shuffled ? blendNote : unavailable ? offlineNote : undefined} onclick={() => void setBuilder.play()}>
          <Icon name="vinyl" size={16} />{t('Играть со сведением')}
        </button>
      </footer>
      {/if}
    </div>
  </div>
{/if}

<style>
  .versions { min-height: var(--ctl-s); height: auto; font-size: calc(var(--fs-2) * var(--fs, 1)); white-space: normal; }
  .versions-list { gap: var(--sp-3); padding: var(--sp-1); }
  .build {
    display: flex;
    justify-content: space-between;
    align-items: center;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }
  .availability {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-2);
    color: var(--text-2);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  .status-lines { display: grid; gap: var(--sp-1); min-width: 0; flex: 1 1 285px; overflow-wrap: anywhere; }
  .status-lines b, .status-lines span:first-child { color: var(--text); }
  .build .check-files { margin-inline-start: auto; }
  .build .rebuild, .build .check-files, .availability .btn {
    height: var(--ctl-s);
    padding-inline: var(--sp-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .pin {
    display: grid;
    place-items: center;
    flex: none;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 50%;
    color: var(--text-2);
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease);
  }
  .pin[aria-pressed=false]:hover:not(:disabled), li.pinned { background: var(--hover); }
  .pin[aria-pressed=true] { background: var(--accent); color: var(--accent-ink); }
  .back {
    position: fixed;
    inset: 0;
    z-index: 70;
    background: rgba(0, 0, 0, 0.45);
    backdrop-filter: blur(14px) saturate(1.1);
    -webkit-backdrop-filter: blur(14px) saturate(1.1);
  }
  .wrap {
    position: fixed;
    inset: 0;
    z-index: 71;
    display: grid;
    place-items: center;
    pointer-events: none;
  }
  .sheet {
    pointer-events: auto;
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
    width: min(560px, calc(100vw - 48px));
    max-height: calc(100vh - 96px);
    padding: var(--sp-5);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--surface-2) 94%, transparent);
    border: 1px solid var(--border-strong);
    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.55);
  }
  header {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
  }
  h2 {
    flex: 1;
    margin: 0;
    font-size: calc(var(--fs-sub) * var(--fs, 1));
    font-weight: 700;
    color: var(--text);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .close {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 50%;
    color: var(--text-2);
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease);
  }
  .close:hover {
    background: var(--hover);
    color: var(--text);
  }
  .cut {
    margin: 0 0 var(--sp-3);
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .control {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }
  .energy-title {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: var(--sp-1);
    flex: 1 0 auto;
  }
  .editing .energy-title { flex-grow: 0; }
  .energy .energy-mode {
    height: var(--ctl-s);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    padding-inline: var(--sp-3);
  }
  .control > .label {
    flex: 1 0 auto;
  }
  .time {
    display: grid;
    gap: var(--sp-1);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  .time small {
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .label {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .pills {
    position: relative;
    display: flex;
    gap: var(--sp-1);
    flex-wrap: wrap;
    padding: var(--sp-1);
    border-radius: 999px;
    background: var(--plate);
    align-self: flex-start;
  }
  .pills button {
    position: relative;
    height: var(--ctl-s);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    color: var(--text-2);
    font-weight: 600;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    transition: color var(--fast) var(--ease);
  }
  .pills button.on {
    color: var(--accent-ink);
  }
  .progress {
    display: grid;
    gap: var(--sp-2);
    padding: var(--sp-4) 0;
    color: var(--text);
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .progress small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .bar {
    height: 4px;
    border-radius: 2px;
    background: var(--track);
    overflow: hidden;
  }
  .bar i {
    display: block;
    height: 100%;
    background: var(--accent);
    transition: width var(--normal) var(--ease);
  }
  .summary {
    margin: 0;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text-2);
  }
  .summary.rough {
    color: var(--text);
  }
  .rows {
    list-style: none;
    margin: 0;
    padding: 0;
    overflow-y: auto;
    min-height: 0;
    display: grid;
    gap: 2px;
  }
  li {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-1) var(--sp-2);
    border-radius: var(--radius-s);
    transition: background var(--fast) var(--ease);
  }
  li:hover {
    background: var(--hover);
  }
  li.dim .meta { opacity: 0.75; }
  .n {
    width: 2ch;
    text-align: right;
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: grid;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta b {
    font-weight: 600;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text);
  }
  .meta small {
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .tag {
    min-width: 3.2em;
    padding: 2px var(--sp-2);
    border-radius: 999px;
    background: var(--plate);
    color: var(--text-2);
    text-align: center;
    font-variant-numeric: tabular-nums;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .tag.key {
    color: var(--text);
  }
  .tag.none {
    color: var(--text-3);
  }
  /* скачок — точка у строки, в которую ведёт неровный переход */
  .warn {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--danger);
  }
  .lock { display: flex; align-items: center; gap: var(--sp-2); }
  footer {
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: var(--sp-2);
    padding-top: var(--sp-2);
  }
  .btn, .versions-list :global(.btn) {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-2);
    height: var(--ctl-m);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .btn:active:not(:disabled), .versions-list :global(.btn:active:not(:disabled)) {
    transform: scale(0.96);
  }
  .btn:disabled, .versions-list :global(.btn:disabled) {
    opacity: 0.5;
    cursor: default;
  }
  .ghost, .versions-list :global(.ghost) {
    background: var(--hover);
    color: var(--text);
  }
  .ghost:hover:not(:disabled), .versions-list :global(.ghost:hover:not(:disabled)) {
    background: var(--press);
  }
  .main, .versions-list :global(.main) {
    background: var(--text);
    color: var(--bg, #000);
  }
  @media (max-width: 600px), (max-height: 620px) {
    .sheet {
      width: calc(100vw - 24px);
      max-width: 560px;
      max-height: calc(100vh - 24px);
      overflow-y: auto;
      padding: var(--sp-3);
    }
    .sheet > :not(.rows) { flex-shrink: 0; }
    .pills button { padding-inline: var(--sp-2); }
  }
  @media (max-width: 520px) {
    .build .check-files { margin-inline-start: 0; }
    .build:has(.check-files) .summary { flex-basis: 100%; }
    .energy .energy-title { width: 100%; flex-direction: row; align-items: center; justify-content: space-between; }
    .pills {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      width: 100%;
      border-radius: var(--radius-l);
    }
    .meta b,
    .meta small {
      white-space: normal;
      overflow-wrap: anywhere;
    }
    li { gap: var(--sp-2); padding-inline: var(--sp-1); }
    .tag { min-width: 0; padding-inline: var(--sp-1); }
    footer .btn { padding-inline: var(--sp-2); }
    .rows { min-height: 96px; }
  }
  @media (max-width: 520px) {
    .sheet:has(.editing) { gap: var(--sp-2); }
    .sheet:has(.editing) .rows { min-height: 64px; }
  }
  @media (max-width: 380px), (max-width: 520px) and (max-height: 730px) {
    .sheet:has(.editing) .rows { overflow: visible; flex-shrink: 0; }
  }
  @media (max-width: 520px), (max-height: 740px) {
    .sheet:has(.availability) { gap: var(--sp-2); max-height: calc(100vh - 24px); overflow-y: auto; }
    .sheet:has(.availability) > :not(.rows) { flex-shrink: 0; }
  }
  @media (max-width: 520px) and (max-height: 790px), (max-height: 680px) {
    .sheet:has(.availability) .rows { overflow: visible; flex-shrink: 0; }
  }
  @media (max-height: 620px) {
    .rows { overflow: visible; flex-shrink: 0; }
  }
  @media (prefers-reduced-motion: reduce) {
    .bar i {
      transition: none;
    }
  }
</style>
