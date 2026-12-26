<script lang="ts">
  import { onDestroy } from 'svelte'
  import { api, type Playlist, type TravelPreview } from '../../lib/api'
  import { onImportScopeChange } from '../../lib/import-scope'
  import { settings } from '../../lib/settings.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { removedTracks } from '../../lib/removed-tracks.svelte'
  import { t, tn } from '../../lib/i18n.svelte'
  import { bytesText } from '../../lib/downloads-core'
  import { toast } from '../../lib/toast.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import type { Snippet } from 'svelte'

  type Row = { title: string; hint?: string; label: string; disabled?: boolean; onclick: () => void }
  let { action }: { action: Snippet<[Row]> } = $props()

  let open = $state(false)
  let lists = $state.raw<Playlist[]>([])
  let ids = $state<string[]>([])
  let plan = $state.raw<TravelPreview | null>(null)
  let message = $state('')
  let pending = $state(false)
  let saving = $state(false)
  let owner: string | undefined
  let revision = 0
  const fits = $derived(plan && (plan.free === null || plan.bytes <= plan.free))
  const tracks = (n: number) => n + ' ' + tn(n, ['трек', 'трека', 'треков'])

  function reset() {
    revision++
    open = pending = saving = false
    owner = undefined
    lists = []
    ids = []
    plan = null
    message = ''
  }

  onDestroy(onImportScopeChange(reset))
  onDestroy(reset)

  async function choose() {
    reset()
    open = true
    pending = true
    const ticket = revision
    owner = settings.verifiedProfileStamp()
    try {
      if (!owner) throw Error()
      const result = await api.playlists()
      if (ticket === revision && owner === settings.verifiedProfileStamp()) {
        lists = result.filter(p => !p.hidden && p.track_count > 0)
      }
    } catch {
      if (ticket === revision) message = t('Не удалось рассчитать размер загрузки')
    } finally {
      if (ticket === revision) pending = false
    }
  }

  function select(id: string, on: boolean) {
    if (saving) return
    ids = on ? [...ids, id] : ids.filter(x => x !== id)
    void estimate()
  }

  async function estimate(confirm = false) {
    if (saving || (confirm && (pending || !plan || !fits || !plan.count || offline.on))) return
    if (!owner || owner !== settings.verifiedProfileStamp()) return reset()
    const ticket = ++revision
    const stamp = confirm && plan ? plan.stamp : null
    plan = null
    pending = ids.length > 0
    message = ''
    if (!pending) return
    saving = confirm
    try {
      const result = await api.travelPlaylists(owner, [...ids], [...removedTracks.refs], stamp)
      if (ticket !== revision || owner !== settings.verifiedProfileStamp()) return
      if (confirm) {
        toast.show(t('Скачивание: {n}', { n: tracks(result.added) }))
        reset()
      } else plan = result
    } catch (error) {
      if (ticket !== revision) return
      message = String(error) === 'no_space' ? t('Не хватает места для загрузки')
        : confirm ? t('Список или настройки изменились. Проверь оценку ещё раз.') : t('Не удалось рассчитать размер загрузки')
    } finally {
      if (ticket === revision) pending = saving = false
    }
  }
</script>

{@render action({ title: t('Плейлисты в дорогу'), hint: t('Выбери списки для оценки. Загрузка начнётся после подтверждения.'),
  label: open ? t('Закрыть') : t('Выбрать плейлисты'), disabled: saving, onclick: () => open ? reset() : choose() })}
{#if open}
  {#each lists as playlist (playlist.id)}
    <Switch title={playlist.name} hint={tracks(playlist.track_count)} on={ids.includes(playlist.id)} disabled={saving}
      onchange={on => select(playlist.id, on)} />
  {/each}
  <div aria-live="polite">
    {#if pending}
      <p>{t('Загрузка…')}</p>
    {:else if message}
      {@render action({ title: message, label: t('Повторить'), onclick: choose })}
    {:else if !lists.length}
      <p>{t('Своих плейлистов пока нет')}</p>
    {:else if plan?.count}
      {@render action({ title: t('Оценка загрузки') + ' · ' + tracks(plan.count) + ' · ~' + bytesText(plan.bytes),
        hint: t('Не хватает обложек: {covers}. Текстов: {lyrics}', { covers: plan.covers, lyrics: plan.lyrics })
          + (plan.free == null ? '' : ' · ' + t('свободно {n}', { n: bytesText(plan.free) })),
        label: t('Скачать'), disabled: !fits || offline.on, onclick: () => estimate(true) })}
      {#if !fits}<p>{t('Не хватает места для загрузки')}</p>{/if}
      {#if offline.on}<p>{t('Офлайн-режим')}</p>{/if}
    {:else if plan}
      <p>{t('Нечего скачивать')}</p>
    {/if}
  </div>
{/if}
