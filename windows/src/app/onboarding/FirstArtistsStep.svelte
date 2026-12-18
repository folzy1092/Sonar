<script lang="ts">
  import Cover from '../../components/Cover.svelte'
  import Icon from '../../components/Icon.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { ACCOUNT_SERVICES } from '../../lib/services'
  import { firstArtists } from '../../lib/first-artists.svelte'
  import { toggleStarter, type ArtistOption, type ArtistSource } from '../../lib/first-artists'

  let { source, generation }: { source: ArtistSource; generation: number } = $props()
  let likes = $state<ArtistOption[]>([])
  let matches = $state<ArtistOption[]>([])
  let selected = $state<ArtistOption[]>([])
  let query = $state('')
  let loading = $state(false)
  let unavailable = $state(false)
  const search = $derived(query.trim())
  const rows = $derived((search ? matches : likes).filter((a) => !selected.some((s) => s.ref === a.ref)))
  const service = $derived(ACCOUNT_SERVICES.find((info) => info.id === source))
  const heading = $derived(search ? t('Результаты поиска') : t('Из твоих лайков в {service}', { service: t(service?.name ?? source) }))

  $effect(() => {
    const src = source
    let cancelled = false
    void firstArtists.likes(src).then((rows) => { if (!cancelled) likes = rows }, () => {})
    return () => { cancelled = true }
  })

  $effect(() => {
    const q = search
    const src = source
    matches = []
    unavailable = false
    loading = q.length > 0
    if (!q) return
    let cancelled = false
    const timer = setTimeout(() => {
      void firstArtists.search(q, src).then(
        (rows) => { if (!cancelled) { matches = rows; loading = false } },
        () => { if (!cancelled) { unavailable = true; loading = false } },
      )
    }, 250)
    return () => { cancelled = true; clearTimeout(timer) }
  })
</script>

{#snippet artist(a: ArtistOption, isSelected: boolean)}
  <button class="artist" aria-pressed={isSelected} onclick={() => selected = toggleStarter(selected, a)} disabled={firstArtists.saving}>
    <Cover url={a.avatar} size={36} radius="50%" />
    <span class="credit">
      <strong title={a.name}>{a.name}</strong>
      {#if a.example}<small title={a.example}>{a.example}</small>{/if}
    </span>
    {#if isSelected}<span class="check"><Icon name="check" size={18} /></span>{/if}
  </button>
{/snippet}

<section class="step" aria-labelledby="first-artists-heading">
  <div class="content">
    <header>
      <h1 id="first-artists-heading">{t('Кого ты слушаешь?')}</h1>
      <p>{t('Выбери одного или двух исполнителей. С них начнутся твои рекомендации в Sonar Mix.')}</p>
    </header>
    <input type="search" bind:value={query} aria-label={t('Поиск исполнителя')} placeholder={t('Поиск исполнителя')} maxlength={100} />
    {#if selected.length}
      <div class="grid" role="group" aria-label={t('Выбранные исполнители')}>
        {#each selected as a (a.ref)}{@render artist(a, true)}{/each}
      </div>
    {/if}
    {#if selected.length === 2}
      <p class="note" role="status">{t('Чтобы выбрать другого, сними одну отметку.')}</p>
    {/if}
    {#if rows.length}
      <h2>{heading}</h2>
      <div class="grid" role="group" aria-label={heading}>
        {#each rows as a (a.ref)}{@render artist(a, false)}{/each}
      </div>
    {:else if search}
      <p class="note" role="status">{loading ? t('Поиск…') : unavailable ? t('Не получилось найти исполнителей. Попробуй ещё раз.') : t('Исполнителей не нашли.')}</p>
    {/if}
    {#if firstArtists.failed}<p class="note" role="alert">{t('Не удалось сохранить выбор. Попробуй ещё раз.')}</p>{/if}
    <footer>
      <button class="primary" onclick={() => void firstArtists.submit(selected, generation)} disabled={!selected.length || firstArtists.saving}>{t('Продолжить')}</button>
      <button class="ghost" onclick={() => void firstArtists.submit([])} disabled={firstArtists.saving}>{t('Пропустить')}</button>
    </footer>
  </div>
</section>

<style>
  .step { position: absolute; inset: 0; overflow: auto; display: grid; padding: 66px var(--sp-6) var(--sp-6); }
  .content { width: min(660px, 100%); margin: auto; display: grid; gap: var(--sp-4); }
  header { text-align: center; }
  h1, h2, p { margin: 0; }
  h1 { font-size: var(--fs-h2); margin-bottom: var(--sp-2); }
  h2 { font-size: var(--fs-sub); }
  p { color: var(--text-2); font-size: var(--fs-meta); line-height: 1.5; }
  input { width: 100%; padding: 10px 12px; color: var(--text); border: 1px solid var(--card-line); border-radius: var(--radius-m); background: var(--plate); }
  .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(240px, 100%), 1fr)); gap: var(--sp-2); }
  .artist { min-width: 0; min-height: 50px; display: flex; align-items: center; gap: var(--sp-3); padding: 7px; border-radius: var(--radius-m); text-align: left; }
  .artist:hover { background: var(--hover); }
  .artist[aria-pressed="true"] { background: var(--plate); }
  .credit { min-width: 0; flex: 1; }
  .credit > * { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .credit small { color: var(--text-2); }
  .check { color: var(--accent); }
  footer { margin-top: var(--sp-2); display: flex; align-items: center; justify-content: center; gap: var(--sp-2); flex-wrap: wrap; }
  footer button { min-height: var(--ctl-m); padding: 0 var(--sp-4); border-radius: var(--radius-m); }
  .primary { color: var(--on-accent); background: var(--accent); font-weight: 650; }
  .primary:disabled { opacity: .46; }
  .ghost:hover { background: var(--hover); }
  button:focus-visible, input:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
</style>
