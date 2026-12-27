<script lang="ts">
  // Профиль другого слушателя (этап 4): тот же вид, что «Как видят мой профиль» (`ProfileView`), но данные — с сервера
  // глазами меня (друг видит «только друзья»). Сверху — кнопка отношения: «Добавить в друзья» / «Запрос отправлен» /
  // «Принять заявку» / «В друзьях»; другу — «Схожесть» на настоящих данных (`GET /users/{u}/taste`).
  import Icon from '../components/Icon.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import { captureLibraryScope } from '../lib/library-scope'
  import { settingsPanel } from './settings-section.svelte'
  import ProfileView from './profile/ProfileView.svelte'
  import { onSocialChange } from '../lib/social-change'
  import { friends } from '../lib/friends.svelte'
  import { fromServerProfile, relationButton, type RelationInfo } from '../lib/friends-core'
  import type { TasteBlock } from './profile/TasteMatch.svelte'
  import { account } from '../lib/account.svelte'
  import { errorText } from '../lib/api'
  import { toast } from '../lib/toast.svelte'
  import { router } from '../app/router.svelte'
  import { offline } from '../lib/offline.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import { dmLive } from '../lib/dm/dm-live.svelte'
  import { t, tn } from '../lib/i18n.svelte'
  import ReactRow from '../components/ReactRow.svelte'
  import { duoMix, type DuoTrack } from '../lib/duo-mix'
  import { cardTrack } from '../lib/inbox-core'
  import { api } from '../lib/api'
  import { mapApi, relatedLookup } from '../lib/artist-map/api'
  import { artistTaste } from '../lib/artist-prefs.svelte'
  import { prefList } from '../lib/artist-prefs-core'
  import { player } from '../player/player.svelte'

  const username = $derived(router.param ?? '')
  let profile = $state<ReturnType<typeof fromServerProfile> | null>(null)
  let relation = $state<RelationInfo | null>(null)
  let taste = $state<TasteBlock | null>(null)
  let failed = $state<string | null>(null)
  let busy = $state(false)
  let loadId = 0

  // Имена могут повторяться после выхода. Проверяем весь исходный просмотр, включая возврат A → B → A.
  function activeView() {
    const sameOwner = captureLibraryScope()
    const generation = account.sessionGeneration
    const server = account.server
    const viewer = account.user?.id
    const page = username
    const request = loadId
    return () => sameOwner() && request === loadId && page === username && account.signedIn
      && account.sessionGeneration === generation && account.server === server && account.user?.id === viewer
  }

  async function load(u: string, clear = false) {
    loadId++
    const current = activeView()
    if (clear) { profile = null; relation = null; taste = null; mixing = false }
    failed = null
    try {
      const [p, r] = await Promise.all([friends.profile(u), friends.relation(u)])
      if (!current()) return
      profile = p
      relation = r
      taste = null
      if (r.relation === 'friend') {
        const m = await friends.taste(u).catch(() => null)
        if (m && current())
          taste = {
            match: m,
            owner: { name: p.display_name || p.username || u, avatar_url: p.avatar_url },
            viewer: { name: account.user?.display_name || t('Я'), avatar_url: account.user?.avatar_url ?? null },
          }
      }
    } catch (e) {
      if (current()) failed = errorText(e)
    }
  }

  $effect(() => {
    if (!account.signedIn || offline.on) {
      loadId++
      profile = null; relation = null; taste = null
      failed = t('Войди в аккаунт Sonar, чтобы открыть профиль')
    } else if (username) void load(username, true)
    return () => { loadId++; busy = false; mixing = false }
  })

  $effect(() => onSocialChange(peer => {
    if (account.signedIn && !offline.on && peer === username) void load(username, true)
  }))

  const button = $derived(relationButton(relation))

  async function press() {
    if (!relation || !button?.action || busy) return
    const current = activeView()
    busy = true
    try {
      if (button.action === 'send') await friends.send(username)
      else if (button.action === 'cancel' && relation.request_id) await friends.decline(relation.request_id)
      else if (button.action === 'accept' && relation.request_id) await friends.accept(relation.request_id)
      else if (button.action === 'remove') {
        const ok = await confirm.ask({ title: t('Убрать @{name} из друзей?', { name: username }), yes: t('Убрать'), no: t('Отмена'), danger: true })
        if (!ok || !current()) return
        await friends.remove(username)
      } else if (button.action === 'unblock') await friends.unblock(username)
      if (current()) await load(username, true)
    } catch (e) {
      if (current()) toast.show(errorText(e))
    } finally {
      busy = false
    }
  }

  /** Личный тред с другом и сразу «Сообщество → Сообщения». */
  async function write() {
    const current = activeView()
    try {
      await dmLive.open(username)
      if (current()) router.go('social', 'chat')
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }

  /** Сколько исполнителей с каждой стороны спрашиваем у карты — каждый запрос идёт в Rust. */
  const DUO_NAMES = 12
  const DUO_EXTRA = 40
  let mixing = $state(false)

  const duoTrack = (x: DuoTrack): DuoTrack => ({ ref: x.ref, title: x.title, artist: x.artist, cover_url: x.cover_url, duration_ms: x.duration_ms ?? 0 })
  const today = () => {
    const d = new Date()
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  }
  const topNames = (names: string[]) => [...new Set(names.filter(Boolean))].slice(0, DUO_NAMES)

  /** «Микс на двоих» (docs/PACK_2.md §11): мои Любимые + что друг открыл в профиле + соседи по карте исполнителей. */
  async function duo() {
    if (!profile || mixing || busy) return
    const current = activeView()
    mixing = true
    try {
      const mine = (await api.favorites()).map(duoTrack)
      if (!current()) return
      const theirs = profile.likes.tracks.map(duoTrack)
      const theirArtists = profile.top_artists.map((a) => a.name)
      const names = [...topNames(mine.map((x) => x.artist)), ...topNames([...theirArtists, ...theirs.map((x) => x.artist)])]
      const lookup = await relatedLookup(names)
      if (!current()) return
      const near = Object.fromEntries(names.map((n) => [n, lookup(n)]))
      const neighbors = [...new Set(Object.values(near).flat())]
      const extra = neighbors.length ? (await mapApi.clusterTracks(neighbors, DUO_EXTRA).catch(() => [])).map(duoTrack) : []
      if (!current()) return
      const never = prefList(artistTaste.prefs).filter((p) => p.level === 'never').map((p) => p.name)
      const mix = duoMix({ day: today(), me: account.user?.username ?? '', friend: username, mine, theirs, theirArtists, near, extra, never })
      if (!mix.length) {
        toast.show(t('Пока не из чего собрать: лайкни что-нибудь'))
        return
      }
      void player.playList(mix.map(cardTrack), 0, `duo:${username}`, t('Микс на двоих'))
    } catch (e) {
      if (current()) toast.show(errorText(e))
    } finally {
      if (current()) mixing = false
    }
  }

  async function block() {
    if (busy) return
    const current = activeView()
    const ok = await confirm.ask({
      title: t('Заблокировать @{name}? Этот человек не сможет писать тебе и звать в друзья.', { name: username }),
      text: t('Если вы в одной комнате, ты выйдешь из неё. Если комнату создал ты, выйдет этот человек.'),
      yes: t('Заблокировать'),
      no: t('Отмена'),
      danger: true,
    })
    if (!ok || !current()) return
    busy = true
    try {
      await friends.block(username)
      if (current()) await load(username, true)
    } catch (e) {
      if (current()) toast.show(errorText(e))
    } finally {
      busy = false
    }
  }
</script>

<div class="page">
  {#if offline.on}
    <EmptyState icon="wifiOff" title={t('Офлайн-режим')} text={t('Нет доступа к сети: включён офлайн-режим')} />
  {:else if failed}
    <EmptyState icon="user" title={t('Профиль не открыть')} text={failed} />
    {#if account.signedIn && username}
      <button class="pill retry" onclick={() => load(username, true)}>{t('Повторить')}</button>
    {/if}
  {:else if profile}
    <div class="bar">
      {#if relation?.relation === 'self'}
        <button class="pill" onclick={() => settingsPanel.show('account', 'profile')}><Icon name="user" size={16} />{t('Мой профиль')}</button>
      {/if}
      {#if button}
        <button class="pill" class:primary={button.primary} disabled={!button.action || busy} onclick={press}>
          <Icon name={relation?.relation === 'friend' ? 'check' : 'user'} size={16} />{t(button.label)}
        </button>
      {/if}
      {#if relation?.relation === 'friend'}
        <button class="pill" onclick={write}><Icon name="share" size={16} />{t('Написать')}</button>
      {/if}
      {#if relation?.relation === 'friend' && !offline.on}
        <button class="pill" disabled={mixing || busy} onclick={duo}><Icon name="shuffle" size={16} />{t('Микс на двоих')}</button>
      {/if}
      {#if relation?.mutual}
        <span class="mutual">{tn(relation.mutual, ['{n} общий друг', '{n} общих друга', '{n} общих друзей']).replace('{n}', String(relation.mutual))}</span>
      {/if}
      {#if relation && relation.relation !== 'blocked' && relation.relation !== 'self'}
        <button class="ghost" disabled={busy} onclick={block}>{t('Заблокировать')}</button>
      {/if}
    </div>
    {#if relation?.relation === 'friend' && profile.now_playing && !offline.on}
      <ReactRow {username} track={profile.now_playing} />
    {/if}
    <ProfileView {profile} loading={false} look={profile.look} {taste} own={relation?.relation === 'self'} />
  {:else}
    <p class="none">{t('Загружаю…')}</p>
  {/if}
</div>

<style>
  .page {
    display: flex;
    flex-direction: column;
    gap: var(--sp-5, 24px);
    padding-top: 34px;
  }
  .bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--sp-3);
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-2);
    height: var(--ctl-m);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text);
    font-weight: 600;
    transition: background var(--fast) var(--ease);
  }
  .retry { align-self: center; }
  .pill:hover:not(:disabled) {
    background: var(--hover);
  }
  .pill.primary {
    background: var(--accent);
    border-color: transparent;
    color: var(--accent-ink);
  }
  .pill:disabled {
    opacity: 0.6;
  }
  .mutual {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .ghost {
    margin-left: auto;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    transition: color var(--fast) var(--ease);
  }
  .ghost:hover {
    color: var(--danger);
  }
  .none {
    color: var(--text-3);
  }
</style>
