<script lang="ts">
  import { onMount, tick } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import { communityEqLibrary, communityEqTicket, communityEqTransport } from '../../lib/community-eq.svelte'
  import {
    EQ_COMMUNITY_NAME_LIMIT, communityEqName, mergeCommunityEq, normalizeCommunityEqName, validCommunityEqGains, type CommunityEqPreset,
  } from '../../lib/community-eq'
  import { t } from '../../lib/i18n.svelte'
  import Select from '../../components/settings/Select.svelte'
  import { eq, type EqPreset } from '../../player/eq.svelte'
  import CommunityEqCurve from './CommunityEqCurve.svelte'

  let { ticket }: { ticket: string } = $props()

  let rows = $state<CommunityEqPreset[]>([])
  let cursor = $state<string | null>(null)
  let loaded = $state(false)
  let busy = $state<'list' | 'publish' | 'remove' | null>(null)
  let listFailed = $state(false)
  let feedback = $state('')
  let problem = $state('')
  let publishOpen = $state(false)
  let name = $state('')
  let selected = $state.raw<EqPreset | null>(null)
  const sources = $derived(eq.userPresets.filter((p) => validCommunityEqGains(p.gains)))
  // Имена не уникальны. При удалении нельзя незаметно выбрать соседнюю кривую.
  const missing = $derived(selected !== null && !sources.includes(selected))
  const source = $derived(selected ? String(sources.indexOf(selected)) : 'current')
  const gains = $derived(selected?.gains ?? eq.gains)
  const options = $derived.by(() => {
    const current = t('Текущая кривая')
    const names = sources.map((preset) => preset.name.trim() || t('Без имени'))
    const counts = new Map([[current, 1]])
    for (const label of names) counts.set(label, (counts.get(label) ?? 0) + 1)
    return [{ id: 'current', label: current }, ...names.map((label, i) => ({
      id: String(i), label: counts.get(label)! > 1 ? label + ' · ' + (i + 1) : label,
    }))]
  })
  let confirmRemove = $state<string | null>(null)
  let nameField = $state<HTMLInputElement>()
  let publishToggle = $state<HTMLButtonElement>()
  let catalog = $state<HTMLDivElement>()
  let alive = false

  const normalized = $derived(communityEqName(name))
  const savedIds = $derived(new Set(communityEqLibrary.saved.map((p) => p.id)))
  const current = () => alive && communityEqTicket() === ticket
  const nameLength = $derived([...normalizeCommunityEqName(name)].length)

  async function load(more = false) {
    if (!current() || busy || (more && !cursor)) return
    busy = 'list'
    listFailed = false
    const before = more ? cursor ?? undefined : undefined
    const focused = document.activeElement
    const previousIds = new Set(rows.map((p) => p.id))
    try {
      const page = await communityEqTransport.list(before)
      if (!current()) return
      rows = mergeCommunityEq(more ? rows : [], page.items)
      cursor = page.next_before
      loaded = true
      await tick()
      if (current() && focused && !focused.isConnected && document.activeElement === document.body) {
        const firstNew = rows.find((p) => !previousIds.has(p.id))
        const nextControl = firstNew && catalog?.querySelector<HTMLButtonElement>(`[data-preset-id="${firstNew.id}"] .add-copy`)
        if (nextControl) nextControl.focus()
        else publishToggle?.focus()
      }
    } catch {
      if (current()) listFailed = true
    } finally {
      if (current()) busy = null
    }
  }

  async function openPublish() {
    if (busy) return
    selected = null
    feedback = ''
    publishOpen = true
    problem = ''
    await tick()
    nameField?.focus()
  }

  async function closePublish() {
    publishOpen = false
    problem = ''
    selected = null
    name = ''
    await tick()
    publishToggle?.focus()
  }

  function pickSource(next: string) {
    if (busy === 'publish') return
    selected = next === 'current' ? null : sources[Number(next)]
    name = selected?.name ?? ''
    problem = ''
  }

  /** Старый нативный мост возвращает текст API, а не HTTP-код. Не показываем сырой ответ. */
  function publishError(error: unknown): string {
    if (error === 'eq_preset_limit' || error === 'Сними старый пресет перед публикацией нового') {
      return t('Сними одну публикацию, прежде чем добавить новую')
    }
    if (error === 'too_many' || error === 'Слишком много попыток, попробуй через минуту') {
      return t('Слишком много попыток. Попробуй через минуту')
    }
    return t('Не получилось опубликовать пресет')
  }

  async function publish(e: SubmitEvent) {
    e.preventDefault()
    if (!current() || busy || missing || !normalized || !validCommunityEqGains(gains)) return
    busy = 'publish'
    feedback = ''
    problem = ''
    try {
      const item = await communityEqTransport.publish({ name: normalized, gains: [...gains] })
      if (!current()) return
      rows = mergeCommunityEq([item], rows)
      feedback = t('Пресет опубликован')
      await closePublish()
    } catch (error) {
      if (!current()) return
      problem = publishError(error)
    } finally {
      if (current()) busy = null
    }
  }

  function add(item: CommunityEqPreset) {
    if (!current() || savedIds.has(item.id)) return
    feedback = ''
    problem = ''
    if (communityEqLibrary.add(item, ticket)) feedback = t('Добавлено в «Из сообщества». Звук не изменился')
    else problem = t('Не получилось сохранить копию на этом ПК')
  }

  async function toggleRemove(id: string, open: boolean) {
    confirmRemove = open ? id : null
    await tick()
    catalog?.querySelector<HTMLButtonElement>(`[data-preset-id="${id}"] ${open ? '.danger' : '.unpublish'}`)?.focus()
  }

  async function unpublish(item: CommunityEqPreset) {
    if (!current() || busy || !item.is_mine || confirmRemove !== item.id) return
    busy = 'remove'
    feedback = ''
    problem = ''
    try {
      await communityEqTransport.unpublish(item.id)
      if (!current()) return
      rows = rows.filter((p) => p.id !== item.id)
      confirmRemove = null
      feedback = t('Публикация снята. Уже добавленные копии остались')
      await tick()
      publishToggle?.focus()
    } catch {
      if (current()) problem = t('Не получилось снять публикацию')
    } finally {
      if (current()) busy = null
    }
  }

  onMount(() => {
    alive = true
    void load()
    return () => { alive = false }
  })
</script>

<div class="catalog" bind:this={catalog}>
  {#if !publishOpen}
    <div class="bar">
      <p>{t('Добавь пресет к себе и примени его из эквалайзера, когда захочешь.')}</p>
      <button class="pill primary" type="button" bind:this={publishToggle} aria-disabled={busy !== null}
        onclick={openPublish}>
        <Icon name="plus" size={16} /> {t('Опубликовать свой')}
      </button>
    </div>
  {:else}
    <form class="publish" onsubmit={publish}>
      <div class="fields">
        <div class="source">
          {#if missing}
            <p class="problem" role="alert">{t('Пресет больше недоступен. Выбери другую кривую.')}</p>
            <button type="button" class="pill" onclick={() => pickSource('current')}>{t('Текущая кривая')}</button>
          {:else if !validCommunityEqGains(gains)}
            <p class="problem" role="alert">{t('Проверь значения эквалайзера перед публикацией.')}</p>
          {:else}
            {#if sources.length}
              <Select title={t('Кривая')} value={source} {options} onchange={pickSource} disabled={busy === 'publish'} />
            {:else}
              <b>{t('Текущая кривая')}</b>
              <p>{t('Ты опубликуешь текущие настройки эквалайзера.')}</p>
            {/if}
            <CommunityEqCurve {gains} />
          {/if}
        </div>
        <label>{t('Название')}
          <input bind:this={nameField} bind:value={name} aria-invalid={name.length > 0 && !normalized} aria-describedby="community-eq-name-hint"
            autocomplete="off" disabled={busy === 'publish'} />
          <small id="community-eq-name-hint" class:problem={name.length > 0 && !normalized}>
            {nameLength > 0 && nameLength <= EQ_COMMUNITY_NAME_LIMIT && !normalized ? t('Убери служебные символы из названия') : t('От 1 до 24 символов')} · {nameLength}/{EQ_COMMUNITY_NAME_LIMIT}</small>
        </label>
      </div>
      <p>{t('Другие пользователи Sonar увидят название, кривую и твое имя из профиля.')}</p>
      <div class="actions">
        <button class="pill primary" type="submit" disabled={busy !== null || missing || !normalized || !validCommunityEqGains(gains)}>{t('Опубликовать пресет')}</button>
        <button class="pill" type="button" disabled={busy === 'publish'} onclick={closePublish}>{t('Отмена')}</button>
      </div>
    </form>
  {/if}

  {#if feedback}<p class="feedback" role="status">{feedback}</p>{/if}
  {#if problem}<p class="feedback problem" role="alert">{problem}</p>{/if}

  {#if rows.length}
    <ul class="entries" aria-label={t('Пресеты сообщества')}>
      {#each rows as row (row.id)}
        <li class="entry" data-preset-id={row.id}>
          <div class="info">
            <b dir="auto">{row.name}</b>
            <small dir="auto">{row.author_display_name || t('Без имени')}</small>
          </div>
          <div class="curve"><CommunityEqCurve gains={row.gains} /></div>
          <div class="actions">
            {#if confirmRemove === row.id}
              <button class="pill danger" type="button" disabled={busy !== null} onclick={() => unpublish(row)}>{t('Снять публикацию')}</button>
              <button class="pill" type="button" disabled={busy === 'remove'} onclick={() => toggleRemove(row.id, false)}>{t('Отмена')}</button>
            {:else}
              <button class="pill add-copy" type="button" aria-disabled={savedIds.has(row.id)} onclick={() => add(row)}>
                <Icon name={savedIds.has(row.id) ? 'check' : 'plus'} size={15} />
                {t(savedIds.has(row.id) ? 'Добавлено' : 'Добавить к себе')}
              </button>
              {#if row.is_mine}
                <button class="pill icon unpublish" type="button" aria-label={t('Снять публикацию «{name}»', { name: row.name })}
                  title={t('Снять публикацию')} disabled={busy !== null} onclick={() => toggleRemove(row.id, true)}>
                  <Icon name="trash" size={16} />
                </button>
              {/if}
            {/if}
          </div>
        </li>
      {/each}
    </ul>
  {:else if loaded}
    <p class="empty">{t('Пока нет опубликованных пресетов')}</p>
  {/if}

  {#if listFailed}
    <div class="state" role="group" aria-label={t('Не получилось загрузить пресеты')}>
      <p role="status">{t('Не получилось загрузить пресеты')}</p>
      <button class="pill" type="button" onclick={() => load(loaded)}>{t('Повторить')}</button>
    </div>
  {:else if cursor || busy === 'list'}
    <div class="state">
      {#if busy === 'list'}<p role="status">{t('Загружаем пресеты…')}</p>{/if}
      {#if cursor}<button class="pill" type="button" aria-disabled={busy !== null} onclick={() => load(true)}>{t('Показать еще пресеты')}</button>{/if}
    </div>
  {/if}
</div>

<style>
  .catalog { display: grid; gap: 12px; }
  .bar, .state, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
  .bar { justify-content: space-between; gap: 12px; }
  p { margin: 0; color: var(--text-2); font-size: calc(13px * var(--fs, 1)); line-height: 1.45; }
  .pill { min-height: 34px; padding: 5px 12px; display: inline-flex; gap: 6px; align-items: center; justify-content: center;
    border-radius: 10px; background: var(--plate); border: 1px solid var(--card-line); font-weight: 600;
    transition: background var(--fast) var(--ease), color var(--fast) var(--ease); }
  .pill:not(:disabled):not([aria-disabled="true"]):hover { background: var(--hover); }
  .pill:focus-visible, input:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
  .pill.primary { background: var(--text); color: var(--on-text); }
  .pill.primary:focus-visible { outline-color: var(--text); }
  .pill.primary:not(:disabled):hover { background: var(--text-2); }
  .pill:disabled, .pill[aria-disabled="true"] { opacity: .64; cursor: default; }
  .pill.icon { width: 34px; padding: 0; }
  .problem, label small.problem, .danger { color: var(--danger, #e87171); }
  .entries { display: grid; gap: 7px; padding: 0; margin: 0; list-style: none; }
  .entry { display: grid; grid-template-columns: minmax(0, 1fr) min(140px, 20%) auto; gap: 12px; align-items: center; min-height: 62px; }
  .entry, .publish, .empty { border: 1px solid var(--card-line); border-radius: 14px; padding: 10px 12px; background: var(--plate); }
  .info { min-width: 0; display: grid; gap: 2px; }
  .entry b, .entry small { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .entry small, label small { color: var(--text-3); }
  .publish { display: grid; gap: 10px; }
  .fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 170px), 1fr)); gap: 10px; }
  label { display: grid; align-content: start; gap: 5px; font-size: calc(13px * var(--fs, 1)); font-weight: 600; min-width: 0; }
  .source { display: grid; gap: 4px; min-width: 0; align-content: start; font-size: calc(14px * var(--fs, 1)); }
  .source :global(.set-row) { padding: 0; --set-label-min: 100%; row-gap: 5px; }
  .source :global(.set-text b) { font-size: calc(13px * var(--fs, 1)); }
  .source :global([role="listbox"]) { min-width: 100%; max-width: 100%; }
  .source .pill { justify-self: start; }
  input[aria-invalid="true"] { border-color: var(--danger, #e87171); }
  input { width: 100%; min-width: 0; min-height: 34px; padding: 5px 8px; border-radius: 8px;
    background: var(--surface-2); color: var(--text); border: 1px solid var(--border-strong); }
  @media (max-width: 820px) {
    .entry { grid-template-columns: minmax(0, 1fr) auto; }
    .curve { display: none; }
  }
  @media (max-width: 545px) { .entry { grid-template-columns: minmax(0, 1fr); gap: 6px; } }
</style>
