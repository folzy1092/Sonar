<script lang="ts">
  import { onMount } from 'svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import { api, type Track } from '../lib/api'
  import { fallbackOrder } from '../lib/fallback'
  import { durationLong } from '../lib/format'
  import { t } from '../lib/i18n.svelte'
  import { manualQuery } from '../lib/import'
  import { importScopeEpoch } from '../lib/import-scope'
  import { offline } from '../lib/offline.svelte'
  import { parseRef } from '../lib/services'
  import { settings } from '../lib/settings.svelte'

  interface Props {
    source: Track
    automatic: Track | null
    pick: (track: Track) => void
    close: () => void
  }
  let { source, automatic, pick, close }: Props = $props()
  let query = $state('')
  let results = $state.raw<Track[]>([])
  let busy = $state(false)
  let failed = $state(false)
  let seq = 0
  let submitted = $state(false)
  const scope = importScopeEpoch()

  // Остальные 9 999 строк не тянут с собой выдачу всех сервисов в IPC и память.
  async function search() {
    const q = query.trim()
    if (offline.on || !q || scope !== importScopeEpoch()) return
    submitted = true
    const id = ++seq
    results = []
    busy = true
    failed = false
    const order = fallbackOrder(settings.get('audio.fallback_order')).filter(id => id !== 'local')
    const stamp = settings.verifiedProfileStamp()
    const replies = await Promise.allSettled(order.map(s => api.search(q, s, 8, stamp)))
    if (id !== seq || scope !== importScopeEpoch() || offline.on) return
    busy = false
    failed = replies.every(r => r.status === 'rejected')
    const unique = new Map<string, Track>()
    for (const [i, reply] of replies.entries()) {
      if (reply.status !== 'fulfilled') continue
      for (const track of reply.value) {
        const ref = parseRef(track.ref)
        if (ref?.kind === 'track' && ref.service.id === order[i] && track.available &&
            track.ref !== automatic?.ref && !unique.has(track.ref)) unique.set(track.ref, track)
      }
    }
    results = Array.from(unique.values())
  }
  onMount(() => {
    query = manualQuery(source)
    void search()
    return () => { seq++ }
  })
</script>

<div class="choice">
  <form onsubmit={e => { e.preventDefault(); void search() }}>
    <input type="search" aria-label={t('Поиск')} bind:value={query} oninput={() => { seq++; results = []; busy = failed = submitted = false }} />
    <button type="submit" class="btn press" disabled={!query.trim() || busy || offline.on}>{t('Поиск')}</button>
    <button type="button" class="btn ghost press" onclick={close}>{t('Закрыть')}</button>
  </form>
  <small>{t('Автовыбор')} · {automatic ? automatic.artist + ' — ' + automatic.title : t('Не нашёлся')}</small>
  {#if submitted && !results.length}
    <p role="status">{busy ? t('Ищу…') : failed ? t('Сервисы не ответили. Проверь подключение.') : t('Ничего не нашлось')}</p>
  {/if}
  {#each results as track (track.ref)}
    {@const service = parseRef(track.ref)?.service}
    <button class="option press" onclick={() => pick(track)}>
      {#if service}<SourceIcon service={service.id} size={16} />{/if}
      <span>{track.artist} — {track.title}{track.explicit ? ' · ' + t('Нецензурная лексика') : ''}</span>
      <small>{service ? t(service.name) : ''} · {durationLong(track.duration_ms)}</small>
    </button>
  {/each}
</div>

<style>
  .choice { display:grid; gap:8px; margin:4px 0 16px; padding-inline:10px; overflow-wrap:anywhere }
  form,.option { display:flex; align-items:center; gap:8px; flex-wrap:wrap }
  input { flex:1 1 160px; min-width:0; height:38px; border-radius:var(--radius-m); padding-inline:12px; background:var(--plate); user-select:text }
  form .btn { padding:8px 12px; min-height:38px; border-radius:var(--radius-m); background:var(--surface-3); font-size:calc(13px * var(--fs,1)); font-weight:600 }
  form .ghost { color:var(--text-2); background:transparent }
  form .btn:hover:not(:disabled) { background:var(--hover) }
  form .btn:disabled { opacity:.5 }
  .option { text-align:start; padding:8px; border-radius:var(--radius-m); min-height:40px; font-size:calc(14px * var(--fs,1)) }
  .option:hover { background:var(--hover) }
  .option span { flex:1 1 180px }
  small,p { color:var(--text-2); margin:0; font-size:calc(13px * var(--fs,1)) }
</style>
