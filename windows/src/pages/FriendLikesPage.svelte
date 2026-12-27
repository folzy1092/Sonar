<script lang="ts">
  import { untrack } from 'svelte'
  import CollectionHeader from '../components/CollectionHeader.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import ScrollStick from '../components/ScrollStick.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import { router } from '../app/router.svelte'
  import { cleanUsername, USERNAME_RE } from '../lib/avatar'
  import { account } from '../lib/account.svelte'
  import { friends } from '../lib/friends.svelte'
  import { offline } from '../lib/offline.svelte'
  import { tracksText } from '../lib/format'
  import { t } from '../lib/i18n.svelte'
  import { trackMenu } from '../lib/menu.svelte'
  import { player } from '../player/player.svelte'
  import { FriendLikesList } from './profile/friend-likes-list.svelte'

  const username = cleanUsername(router.param ?? '')
  const context = 'profile-likes:' + username
  const title = $derived(t('Любимые {name}', { name: '@' + username }))
  const scope = $derived(USERNAME_RE.test(username) && !offline.on && account.signedIn && account.user
    ? JSON.stringify([account.sessionGeneration, account.user.id, account.server]) : null)
  const list = new FriendLikesList()
  const windowSize = 50
  let shown = $state(windowSize)
  let loadedFor = $state<string | null>(null)
  let tracksEl = $state<HTMLDivElement>()
  const canShow = $derived(!!scope && scope === loadedFor)
  const moreCount = $derived(Math.max(0, list.count - Math.min(shown, list.tracks.length)))
  const hasMore = $derived(list.next !== null || shown < list.tracks.length)

  function active(key: string) {
    return scope === key && loadedFor === key
  }

  function read(key: string, all = false) {
    return list.read((after) => friends.likes(username, after), () => active(key), all)
  }

  $effect(() => {
    const key = scope
    untrack(() => {
      list.reset()
      shown = windowSize
      loadedFor = key
      if (key) void read(key)
    })
    const rows = untrack(() => tracksEl)
    return () => {
      list.invalidate()
      // Открытое меню принадлежало строкам этой страницы.
      if (trackMenu.target && rows?.contains(trackMenu.anchor)) trackMenu.close()
    }
  })

  async function more() {
    const key = loadedFor
    if (!key || !active(key) || list.busy) return
    if (list.tracks.length > shown) shown += windowSize
    else if (await read(key) && active(key)) shown += windowSize
  }

  async function queue(kind: 'play' | 'shuffle' | 'append', ref?: string) {
    const key = loadedFor
    if (!key || !active(key) || list.busy || !list.tracks.length) return
    const intent = player.recommendationIntentGeneration
    if (list.next !== null && !await read(key, true)) return
    if (!active(key) || player.recommendationIntentGeneration !== intent) return
    const tracks = $state.snapshot(list.tracks)
    const index = ref ? tracks.findIndex((track) => track.ref === ref) : 0
    if (!tracks.length || index < 0) return
    if (kind === 'shuffle') void player.playShuffled(tracks, context, title)
    else if (kind === 'append') void player.addToQueue(tracks, false)
    else void player.playList(tracks, index, context, title)
  }
</script>

{#if canShow && list.status === 'ready'}
  <CollectionHeader
    {title}
    {context}
    titleIcon="heart"
    icon="heart"
    meta={tracksText(list.count)}
    disabled={list.busy || !list.tracks.length}
    onplay={() => queue('play')}
    onshuffle={() => queue('shuffle')}
    onqueue={() => queue('append')}
  >
    {#snippet subtitle()}{t('Плейлист из профиля')}{/snippet}
  </CollectionHeader>
{/if}

<ScrollStick target={tracksEl} />
<div data-library-rows class="tracks" bind:this={tracksEl} aria-busy={canShow && list.busy}>
  {#if offline.on}
    <EmptyState icon="wifiOff" title={t('Нужна сеть')} text={t('Друзья живут на сервере: выключи офлайн-режим, чтобы их увидеть.')} />
  {:else if !account.signedIn}
    <EmptyState icon="user" title={t('Войди в аккаунт Sonar, чтобы открыть профиль')} />
  {:else if !USERNAME_RE.test(username)}
    <EmptyState icon="heart" title={t('Плейлист скрыт или удалён')} />
  {:else if !canShow || list.status === 'loading'}
    <p class="status" role="status">{t('Загрузка…')}</p>
  {:else if list.status === 'missing'}
    <EmptyState icon="heart" title={t('Плейлист скрыт или удалён')} />
  {:else if list.status === 'error'}
    <EmptyState icon="heart" title={t('Не получилось открыть плейлист')} text={t('Сервер Sonar не ответил. Попробуй ещё раз чуть позже.')} />
    <button class="more press" onclick={() => loadedFor && read(loadedFor)}>{t('Повторить')}</button>
  {:else if !list.tracks.length}
    <EmptyState icon="heart" title={t('Плейлист пока пуст')} />
  {:else}
    <div class="track-table">
      {#each list.tracks.slice(0, shown) as track, index (track.ref)}
        <TrackRow {track} {index} onplay={() => queue('play', track.ref)} />
      {/each}
    </div>
    {#if list.busy}<p class="status" role="status">{t('Загрузка…')}</p>{/if}
    {#if list.failed}
      <p class="status" role="status">{t('Сервер Sonar не ответил. Попробуй ещё раз чуть позже.')}</p>
    {/if}
    {#if hasMore}
      <button class="more press" disabled={list.busy} onclick={more}>
        {list.failed ? t('Повторить') : t('и ещё {n}', { n: tracksText(moreCount) })}
      </button>
    {/if}
  {/if}
</div>

<style>
  .tracks {
    flex: 1;
    min-height: 0;
    overflow: auto;
    scrollbar-width: none;
    padding-bottom: 24px;
  }
  .status {
    color: var(--text-3);
    margin: var(--sp-3) 0;
  }
  .more {
    margin: var(--sp-2) 0;
    padding: var(--sp-2) var(--sp-3);
    border-radius: var(--radius-m);
    background: var(--plate);
    color: var(--text);
  }
  .more:hover:not(:disabled) { background: var(--hover); }
  .more:disabled { opacity: .6; }
</style>
