<script lang="ts">
  import { tick } from 'svelte'
  import Cover from '../components/Cover.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import IconButton from '../components/IconButton.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import { account } from '../lib/account.svelte'
  import { api, errorText, type DupeListId, type ListTrack, type Playlist } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { captureLibraryScope } from '../lib/library-scope'
  import { library } from '../lib/library.svelte'
  import { editionPair, readSeparations, workGroups } from '../lib/library-editions'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { offline } from '../lib/offline.svelte'
  import { ordinaryAccess } from '../lib/playlist-access'
  import { serviceOf } from '../lib/services'
  import { settings } from '../lib/settings.svelte'
  import { toast } from '../lib/toast.svelte'
  import { formatTime, player } from '../player/player.svelte'
  import { queueOwner } from '../player/queue-shelf'
  import { accountKeyOf } from '../player/snapshot'

  let { list }: { list: DupeListId } = $props()
  const owner = $derived(queueOwner(account.server,accountKeyOf(account)))
  const scope = $derived(settings.verifiedProfileStamp())
  const key = $derived(owner && scope ? 'sonar.editions.v1.' + JSON.stringify([owner,list]) : null)
  let source = $state.raw<{rows:ListTrack[]; playlist?:Playlist}>()
  let error = $state('')
  let apart = $state.raw(new Set<string>())
  let exceptions = $state<HTMLElement>()
  let panel = $state<HTMLElement>()
  let limit = $state(25)
  const access = $derived(source?.playlist && ordinaryAccess(source.playlist,source.rows,myQuotasOn()))
  const result = $derived(workGroups(source?.rows ?? [],apart))

  $effect(() => {
    void library.version
    void account.sessionGeneration
    void scope
    const current = captureLibraryScope()
    let live = true
    source = undefined
    apart = readSeparations(key)
    error = ''
    const request = list === 'favorites' ? api.favorites().then(rows => ({rows})) :
      api.playlist(list).then(playlist => {
        if (playlist.id !== list || !playlist.tracks) throw new Error(t('Объект больше недоступен'))
        return {rows:playlist.tracks,playlist}
      })
    void request.then(data => {
      if (live && current()) source = data
    }).catch(e => { if (live && current()) error = errorText(e) })
    return () => { live = false }
  })

  function separate(a: ListTrack, b: ListTrack, on: boolean) {
    if (!key || !source?.rows.includes(a) || !source.rows.includes(b)) return
    const next = new Set(apart)
    const pair = editionPair(a.ref,b.ref)
    if (on) next.add(pair)
    else next.delete(pair)
    try {
      localStorage.setItem(key,JSON.stringify([...next]))
      apart = next
      void tick().then(() => (exceptions ?? panel?.querySelector<HTMLButtonElement>('button.press'))?.focus())
    } catch { toast.show(t('Не удалось сохранить изменения на этом устройстве')) }
  }

  function play(row: ListTrack) {
    if (!source?.rows.includes(row) || (access && !access.allows(row.item_id))) return
    void player.playList([row],0,list === 'favorites' ? list : 'playlist:'+list, source.playlist?.name ?? t('Любимые'))
  }
</script>

{#if error}
  <EmptyState icon="key" title={t('Не получилось найти дубли')} text={error} />
{:else if !source}
  <p role="status">{t('Загружаю…')}</p>
{:else}
  <div bind:this={panel}>
  {#if result.detached.length}
    <details>
      <summary bind:this={exceptions}>{t('Разъединённые версии')}</summary>
      {#each result.detached as [a,b] (editionPair(a.ref,b.ref))}
        <div class="exception">
          <span>{a.artist} · {a.title} / {b.title}</span>
          <button class="press" onclick={() => separate(a,b,false)}>{t('Вернуть в группу')}</button>
        </div>
      {/each}
    </details>
  {/if}
  {#each result.groups.slice(0,limit) as group (group.items[0].ref)}
    <section>
      <h2>{group.title} · {group.items[0].artist}</h2>
      {#each group.items as item, index (item.ref)}
        {@const service = serviceOf(item.ref)}
        {@const held = access && !access.allows(item.item_id)}
        {@const available = item.available && offline.allows(item)}
        <div class="recording">
          <Cover url={item.cover_url} source={item.ref} size={40}/>
          <div class="name">
            <strong>{item.title}</strong>
            <small>
              {#if service}<SourceIcon {service} size={13} plain />{/if}
              {formatTime(item.duration_ms)}
              {#if held}<Icon name="lock" size={14}/>{t('За лимитом этого плейлиста')}
              {:else if !available}{t('недоступен')}{/if}
            </small>
          </div>
          <IconButton icon="play" label={t('Слушать')+' · '+item.title} disabled={!!held || !available} onclick={() => play(item)} />
          {#if index > 0}
            <button class="press" disabled={!key} onclick={() => separate(group.items[0],item,true)}>{t('Это разные песни')}</button>
          {/if}
        </div>
      {/each}
    </section>
  {/each}
  {#if result.groups.length > limit}<button class="press" onclick={() => limit += 25}>{t('Показать ещё')}</button>{/if}
  {#if !result.groups.length}<p>{t('Версий пока нет')}</p>{/if}
  </div>
{/if}

<style>
  section, details { background:var(--plate); border:1px solid var(--card-line); box-shadow:var(--sheen); padding:var(--sp-3); border-radius:var(--radius-l); margin-bottom:var(--sp-3); }
  h2 { margin:0 0 var(--sp-2); font-size:calc(var(--fs-sub) * var(--fs,1)); overflow-wrap:anywhere; }
  .recording, .exception, small { display:flex; align-items:center; gap:var(--sp-2); flex-wrap:wrap; }
  .recording, .exception { padding-block:var(--sp-2); }
  .recording + .recording { border-top:1px solid var(--card-line); }
  .name, .exception span { flex:1 1 140px; min-width:0; overflow-wrap:anywhere; }
  small {color:var(--text-2); margin-top:var(--sp-1); }
  summary { cursor:pointer; }
  .press {min-height:var(--ctl-s); border-radius:var(--radius-m); background:var(--plate); padding-inline:var(--sp-3); }
  .press:hover { background:var(--hover); }
</style>
