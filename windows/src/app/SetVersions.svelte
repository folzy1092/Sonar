<script lang="ts">
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'
  import { account } from '../lib/account.svelte'
  import { accountKeyOf } from '../player/snapshot'
  import { setBuilder, CURVE_TEXT } from '../player/blend/set-builder.svelte'
  import { readVersions, sameSource, versionKey, type SetVersion } from '../player/blend/set-versions'
  import { KIND_TEXT } from '../player/blend/view'
  import { formatTime } from '../player/player.svelte'

  let { back }: { back: () => void } = $props()
  const open = setBuilder.open!
  const key = versionKey(account.server, accountKeyOf(account), open.source)
  let versions = $state.raw<SetVersion[]>([])
  let stale = $state<string[]>([])
  let selected = $state<string | null>(null)
  let message = $state('')
  let readable = $state(false)
  const busy = $derived(setBuilder.validating || setBuilder.checking)
  try {
    if (!key) throw new Error()
    versions = readVersions(key)
    readable = true
  } catch {
    message = t('Не удалось восстановить версию')
  }

  async function save(v?: SetVersion) {
    if (!key || busy || open !== setBuilder.open || key !== versionKey(account.server, accountKeyOf(account), open.source)) return
    message = ''
    const next = await setBuilder.version(key, v)
    if (!next) message = v ? t('Не удалось восстановить версию') : t('Не удалось сохранить версию')
    else if (next === 'changed') {
      if (v) stale = [...stale, v.id]
      selected = null
      message = t('Источник изменился')
    } else if (v) back()
    else {
      versions = next
      message = t('Версия сохранена')
    }
  }
</script>

<div class="bar">
  <button class="btn ghost" disabled={busy} onclick={back}>{t('Назад')}</button>
  <button class="btn main" disabled={busy || !readable} onclick={() => void save()}>{t('Сохранить версию')}</button>
</div>
{#if message}<p role="status">{message}</p>{/if}
{#if readable && !versions.length}<p>{t('Сохранённых версий пока нет.')}</p>{/if}
{#each versions as v (v.id)}
  {@const changed = stale.includes(v.id) || !sameSource(v, open.tracks)}
  <section>
    <strong>{v.undo ? t('До восстановления') + ' · ' : ''}{new Date(v.createdMs).toLocaleString()}</strong>
    <span>{t(CURVE_TEXT[v.curve])} · {tracksText(v.order.length)} · {t('Закреплено {n}', { n: v.pins.length })}</span>
    {#if v.estimateMs}<span>{t('Сохранённая версия')} · ≈ {formatTime(v.estimateMs)}</span>{/if}
    <details>
      <summary>{t('Точки переходов')}</summary>
      {#each v.order as slot, i}
        {@const point = v.transitions[i]}
        <div class="point">
          <b>{i + 1}. {v.replacement?.slot === slot ? v.replacement.ref : v.source[slot].title}</b>
          {#if point && point.kind !== 'unknown'}
            <span>{point.kind === 'crossfade' ? t('Кроссфейд') : t(KIND_TEXT[point.kind].name)}
              · {formatTime(point.outMs)} → {formatTime(point.inMs)} · {t('Внахлёст {time}', { time: formatTime(point.overlapMs) })}</span>
          {:else if point}
            <span>{t('Без точек перехода')}</span>
          {/if}
        </div>
      {/each}
    </details>
    {#if changed}
      <strong>{t('Источник изменился')}</strong>
    {:else if selected === v.id}
      <strong>{t('Восстановить версию?')}</strong>
      <span>{t('Текущая версия останется на этом устройстве.')} {t('Настройки звука останутся текущими.')}</span>
      <div class="bar">
        <button class="btn ghost" disabled={busy} onclick={() => selected = null}>{t('Отмена')}</button>
        <button class="btn main" disabled={busy} onclick={() => void save(v)}>{t('Восстановить версию')}</button>
      </div>
    {:else}
      <button class="btn ghost" disabled={busy} onclick={() => selected = v.id}>{t('Восстановить версию')}</button>
    {/if}
  </section>
{/each}

<style>
  section, .point { display: grid; gap: var(--sp-1); padding-block: var(--sp-2); overflow-wrap: anywhere; }
  section { border-top: 1px solid var(--border); }
  span, p { font-size: calc(var(--fs-2) * var(--fs, 1)); color: var(--text-2); font-variant-numeric: tabular-nums; }
  .bar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: var(--sp-2); }
  summary { cursor: pointer; padding-block: var(--sp-2); }
  .btn { justify-self: start; white-space: normal; height: auto; min-height: var(--ctl-s); }
</style>
