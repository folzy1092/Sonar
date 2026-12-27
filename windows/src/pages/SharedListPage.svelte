<script lang="ts">
  // Открытая ссылка на плейлист или альбом `try-sonar.ru/p/<код>` / `sonar://playlist/<код>` (docs/PACK_2.md §7):
  // снимок с сервера — шапка, треки строками, «Слушать» и ⊕ «В мои плейлисты» (копия своим плейлистом с
  // `source_ref = sonar:p/<код>`; второй раз — тост «Уже в твоих плейлистах», COMMUNITY Э10). Параметр роутера — код.
  // Параметр `@ник/id` — открытый плейлист из профиля друга (FIXES Э5в §1): тот же экран, данные —
  // `GET /public/users/{ник}/playlists/{id}`, копия помнит источник `sonar:u/<ник>/<id>`.
  import CollectionHeader from '../components/CollectionHeader.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import ScrollStick from '../components/ScrollStick.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import { api, type Track } from '../lib/api'
  import { account } from '../lib/account.svelte'
  import { durationText, tracksText } from '../lib/format'
  import { listSource, parseSnapshot, snapshotTracks, type ListSnapshot } from '../lib/list-share'
  import { PixelCollage } from '../lib/pixel-collage.svelte'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import { router } from '../app/router.svelte'
  import { player } from '../player/player.svelte'
  import { community } from '../lib/community.svelte'
  import { onDestroy } from 'svelte'
  import { watchListAccess } from '../lib/list-share-watch'
  import { importScopeEpoch, onImportScopeChange } from '../lib/import-scope'
  import { importStamp, saveToMine } from '../lib/save-mine.svelte'
  import { friends } from '../lib/friends.svelte'
  import { confirm } from '../lib/confirm.svelte'

  const code = router.param ?? ''
  const context = `shared:${code}`
  // `@ник/id` — плейлист из профиля друга, а не ссылка `/p/<код>`
  const fromProfile = code.startsWith('@') ? code.slice(1).split('/') : null

  let snap = $state<ListSnapshot | null>(null)
  let tracks = $state<Track[]>([])
  let status = $state<'loading' | 'ready' | 'missing' | 'offline' | 'error'>('loading')
  let saving = $state(false)
  let concealed = $state(false)
  let tracksEl: HTMLDivElement | undefined = $state()

  const pc = new PixelCollage()
  $effect(() => pc.set(tracks))
  const total = $derived(tracks.reduce((s, x) => s + x.duration_ms, 0))
  const title = $derived(snap ? (snap.kind === 'album' && snap.artist ? `${snap.name} — ${snap.artist}` : snap.name) : '')
  /** Показано меньше, чем в плейлисте: снимок держит первые 200, а `truncated` сервер ставит только за 1000. */
  const cut = $derived(!!snap?.total && snap.total > tracks.length)

  let scopeToken = '', revision = 0
  onDestroy(onImportScopeChange(() => {
    revision++
    snap = null
    tracks = []
    status = 'error'
  }))
  async function load() {
    const ticket = ++revision, stamp = importStamp()
    const valid = () => ticket === revision && stamp === importStamp()
    if (offline.on) {
      status = 'offline'
      return
    }
    try {
      const data = fromProfile ? await profilePlaylist(fromProfile[0], fromProfile[1] ?? '') : await account.sharedList(code)
      // у ссылки без треков снимка нет (`parseSnapshot` → null), а пустой плейлист друга — обычный плейлист без треков
      if (!valid()) { if (ticket === revision) status = 'error'; return }
      const got = parseSnapshot(data) ?? (fromProfile ? emptyProfileList(data) : null)
      if (!got) {
        status = 'missing'
        return
      }
      const raw = snapshotTracks(got)
      // треки, что уже есть у нас, — полными: снимок не знает исполнителей по отдельности и альбом,
      // а «Сохранить к себе» иначе затёр бы их в кэше
      const known = await api.cachedTracks(raw.map((x) => x.ref)).catch(() => [] as Track[])
      if (!valid()) { if (ticket === revision) status = 'error'; return }
      scopeToken = stamp
      const byRef = new Map(known.map((x) => [x.ref, x]))
      snap = got
      tracks = raw.map((x) => byRef.get(x.ref) ?? x)
      status = 'ready'
    } catch (e) {
      if (ticket !== revision) return
      status = String(e) === 'not_found' || String(e) === 'bad_code' ? 'missing' : 'error'
    }
  }

  /** Плейлист профиля → снимок, как у ссылки: автор — ник, `total` — сколько всего по версии сервера (снимок держит первые 200). */
  async function profilePlaylist(owner: string, id: string) {
    const pl = await friends.playlist(owner, id)
    return { kind: 'playlist', name: pl.name, tracks: pl.tracks, by: owner, total: Math.max(pl.track_count ?? 0, pl.tracks.length) }
  }

  function emptyProfileList(raw: unknown): ListSnapshot | null {
    const data = raw as { name?: unknown; tracks?: unknown[]; by?: unknown } | null
    if (!data || typeof data.name !== 'string' || !data.name.trim() || data.tracks?.length) return null
    return { kind: 'playlist', name: data.name.trim(), tracks: [], ...(typeof data.by === 'string' ? { by: data.by } : {}) }
  }

  void load()

  $effect(() => {
    if (fromProfile || status !== 'ready' || !snap) return
    const ticket = revision
    return watchListAccess(() => account.checkSharedList(code), () => offline.on, (reason) => {
      if (ticket !== revision) return
      revision++
      snap = null
      tracks = []
      scopeToken = ''
      status = reason
    }, value => concealed = value)
  })

  const play = (i: number) => player.playList(tracks, i, context, title)

  async function save() {
    if (!snap || saving) return
    const epoch = importScopeEpoch(), snapshot = snap, owner = scopeToken
    // плейлист друга показан не весь: копия будет короче оригинала — сначала спрашиваем
    if (fromProfile && cut) {
      const ok = await confirm.ask({
        title: t('Сохранить плейлист не целиком?'),
        text: t('Сохранятся только первые {shown} из {total} треков', { shown: tracks.length, total: snap.total ?? tracks.length }),
        yes: t('Сохранить'),
        no: t('Отмена'),
      })
      if (!ok || !snap) return
      if (snap !== snapshot || epoch !== importScopeEpoch()) return
    }
    saving = true
    try {
      // уже сохраняли — тост «Уже в твоих плейлистах» с «Открыть» / «Ещё копия» (COMMUNITY Э10)
      const source = fromProfile ? `sonar:u/${code.slice(1)}` : listSource(code)
      const copy = await saveToMine({ name: snap.name, tracks: $state.snapshot(tracks) as Track[], source, scopeToken: owner })
      if (copy && !fromProfile) community.markSaved(code) // счётчик «сохранили» для популярных плейлистов «Сообщество»
    } finally {
      saving = false
    }
  }
</script>

{#if status === 'ready' && snap && !concealed}
  <CollectionHeader
    title={snap.name}
    titleIcon={snap.kind === 'album' ? 'disc' : 'playlist'}
    image={snap.cover ?? null}
    covers={pc.covers}
    icon={snap.kind === 'album' ? 'disc' : 'playlist'}
    meta={`${tracksText(snap.total ?? tracks.length)}, ${durationText(total)}`}
    {context}
    disabled={!tracks.length}
    onplay={() => play(0)}
    onshuffle={() => player.playShuffled(tracks, context, title)}
    onqueue={() => player.addToQueue(tracks, false)}
  >
    {#snippet subtitle()}
      {fromProfile ? t('Плейлист из профиля') : snap?.kind === 'album' ? t('Альбом по ссылке') : t('Плейлист по ссылке')}{#if snap?.artist}&nbsp;· {snap.artist}{/if}{#if snap?.by}&nbsp;· {fromProfile ? `@${snap.by}` : t('поделился @{name}', { name: snap.by })}{/if}
    {/snippet}
    {#snippet actions()}
      <button class="tool" disabled={saving || !tracks.length} onclick={save}>
        <Icon name="addCircle" size={16} /> {t('В мои плейлисты')}
      </button>
    {/snippet}
  </CollectionHeader>
  {#if fromProfile}
    {#if cut}
      <p class="cut">{t('Показаны первые {shown} из {total} треков', { shown: tracks.length, total: snap.total ?? tracks.length })}</p>
    {/if}
  {:else if cut}
    <p class="cut">{t('В ссылке первые {shown} из {total} треков.', { shown: tracks.length, total: snap.total ?? tracks.length })}</p>
  {/if}
{/if}

<ScrollStick target={tracksEl} />
<div data-library-rows class="tracks" bind:this={tracksEl}>
  {#if status === 'loading' || (status === 'ready' && concealed)}
    <div class="skeleton">{#each { length: 8 } as _, i (i)}<div class="sk"></div>{/each}</div>
  {:else if status === 'offline'}
    <EmptyState icon="wifiOff" title={t('Нужна сеть')} text={t('Ссылку на плейлист открою, когда выключишь офлайн-режим.')} />
  {:else if status === 'missing' && fromProfile}
    <EmptyState icon="playlist" title={t('Плейлист скрыт или удалён')} />
  {:else if status === 'missing'}
    <EmptyState icon="link" title={t('Такой ссылки нет')} text={t('Проверь адрес. Возможно, её автор удалил аккаунт.')} />
  {:else if status === 'error'}
    <EmptyState icon="link" title={t('Не получилось открыть ссылку')} text={t('Сервер Sonar не ответил. Попробуй ещё раз чуть позже.')} />
  {:else if !tracks.length}
    <EmptyState icon="playlist" title={t('Плейлист пока пуст')} />
  {:else}
    <div class="list track-table">
      {#each tracks as x, i (x.ref)}
        <TrackRow track={x} onplay={() => play(i)} />
      {/each}
    </div>
  {/if}
</div>

<style>
  .cut {
    margin: 0 0 var(--sp-2);
    color: var(--text-3);
    font-size: var(--fs-meta);
  }
  .tracks {
    flex: 1;
    min-height: 0;
    margin: 4px 0 0;
    padding: 0 0 24px;
    overflow-y: auto;
    scrollbar-width: none;
  }
  .tracks::-webkit-scrollbar {
    display: none;
  }
  .list {
    display: flex;
    flex-direction: column;
  }
  .skeleton {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .sk {
    height: 56px;
    border-radius: var(--radius-m);
    background: linear-gradient(90deg, var(--plate), var(--hover), var(--plate));
    background-size: 200% 100%;
    animation: shimmer 1.2s linear infinite;
  }
  @keyframes shimmer {
    to {
      background-position: -200% 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .sk {
      animation: none;
    }
  }
</style>
