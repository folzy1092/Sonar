<script lang="ts">
  import RoomSelectionView from '../lib/rooms/RoomSelectionView.svelte'
  import { untrack } from 'svelte'
  import { settingsPanel } from './settings-section.svelte'
  import { shownSonarFailure } from '../lib/sonar-route.svelte'
  // «Сообщество» (глобус, COMMUNITY Э3): кто из друзей играет сейчас, чаты, таблица «Слушатели» (сколько часов музыки за
  // неделю / месяц / всё время — среди друзей или во всём Sonar, своя строка всегда внизу), чарты Sonar и популярные
  // открытые плейлисты (`/p/<код>`). Без входа или сети видна причина недоступности.
  import { roomLive } from '../lib/rooms/room-live.svelte'
  import { windowsRoomText } from '../lib/rooms/windows-copy'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import ChatPreviewLine from '../components/ChatPreviewLine.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import UserFace from '../components/UserFace.svelte'
  import Nick from '../components/profile/Nick.svelte'
  import SonarCharts from '../components/SonarCharts.svelte'
  import { SONAR_REQUEST_FAILED } from '../lib/sonar-connection'
  import { community } from '../lib/community.svelte'
  import { hoursLabel, ownFooter, PERIODS, SCOPES, share, TOP, TOP_MORE, type Period, type Scope } from '../lib/community'
  import { friends, NOW_EVERY_MS } from '../lib/friends.svelte'
  import { joinFriend } from '../lib/friend-join'
  import { dmLive } from '../lib/dm/dm-live.svelte'
  import { groups } from '../lib/groups/groups-live.svelte'
  import { GROUP_TITLES, threadOf } from '../lib/groups/groups-core'
  import { timeline } from '../lib/dm/dm-core'
  import { account } from '../lib/account.svelte'
  import { offline } from '../lib/offline.svelte'
  import { router } from '../app/router.svelte'
  import { cascade } from '../lib/cascade'
  import { indicator } from '../lib/indicator'
  import { lang, t, tn } from '../lib/i18n.svelte'

  let period = $state<Period>('week')
  let scope = $state<Scope>('all')
  let more = $state(false)

  const usable = $derived(account.signedIn && !offline.on && (!account.checked || account.reachable))
  const me = $derived(account.user?.username ?? '')
  const limit = $derived(more ? TOP_MORE : TOP)

  $effect(() => {
    if (!usable) return
    void account.sessionGeneration
    const p = period, s = scope, n = limit
    untrack(() => void community.loadListeners(p, s, n))
  })
  $effect(() => {
    if (!usable) return
    void account.sessionGeneration
    untrack(() => void community.loadPlaylists())
    // треды держит подписка всё время работы Sonar — тянем, только если ещё ни разу не загружали
    if (!dmLive.loaded) void dmLive.load()
    void groups.load()
    void friends.loadNow()
    const id = setInterval(() => document.visibilityState === 'visible' && void friends.loadNow(), NOW_EVERY_MS)
    return () => clearInterval(id)
  })

  // таблица — только та, что за выбранные период, охват и число строк (не старые цифры под новым выбором)
  const shown = $derived(community.listeners?.key === community.keyFor(period, scope, limit) ? community.listeners : null)
  const rows = $derived(shown?.data?.items.slice(0, limit) ?? [])
  const top = $derived(rows[0]?.hours ?? 0)
  const footer = $derived(shown?.data ? ownFooter(shown.data, me, limit) : null)
  const playing = $derived(usable ? friends.now.filter((f) => f.now_playing) : [])
  const chats = $derived(
    dmLive.threads.slice(0, 5).map((th) => ({ th, last: timeline(dmLive.messages, th.id).at(-1) ?? null, unread: dmLive.unreadOf(th.id) })),
  )

  // последнее сообщение каждого группового чата — по времени, один проход на смену ленты
  const groupLast = $derived(new Map(groups.chats.map((g) => [g.id, timeline(groups.messages, threadOf(g.id)).at(-1)])))

  const PERIOD_LABEL: Record<Period, string> = { week: 'Неделя', month: 'Месяц', all: 'Всё время' }
  const SCOPE_LABEL: Record<Scope, string> = { friends: 'Друзья', all: 'Весь Sonar' }

  const join = joinFriend

  function openChat(id: string) {
    dmLive.active = id
    router.go('social', 'chat')
  }

  const hours = (h: number) => t('{n} ч', { n: hoursLabel(h, lang()) })
  const plays = (n: number) => `${n} ${tn(n, ['прослушивание', 'прослушивания', 'прослушиваний'])}`
  const nameOf = (u: string) => dmLive.names.get(u) ?? u
</script>

<div class="community">
  <header class="head">
    <div class="ph">
      <h1>{t('Сообщество')}</h1>
      {#if account.signedIn}
        <button class="link press" onclick={() => settingsPanel.show('account', 'profile')}>{t('Мой профиль')}</button>
      {/if}
      {#if usable && roomLive.usable}
        {@const open = !!roomLive.room || !!roomLive.entryId || roomLive.invites.length > 0}
        <button class="link press" onclick={() => router.go('social', open ? 'room' : 'create')}>
          {open ? windowsRoomText('Открыть комнату') : t('Создать комнату')}
        </button>
      {/if}
    </div>
    <p>{t('Друзья, чаты и то, что слушают в Sonar')}</p>
  </header>

  {#if !account.signedIn}
    <EmptyState icon="group" title={t('Нужен вход')} text={t('Друзья, чаты и слушатели живут на сервере Sonar. Войди в аккаунт.')} />
  {:else if offline.on}
    <EmptyState icon="wifiOff" title={t('Офлайн-режим')} text={t('Включён офлайн-режим: «Сообщество» появится, когда вернётся сеть.')} />
  {:else if account.checked && !account.reachable}
    <EmptyState icon="wifiOff" title={t('Сообщество')} text={account.connectionIssue} />
    <button class="link more" disabled={account.pinging} onclick={() => account.ping(true)}>{t('Повторить')}</button>
  {:else}
    <RoomSelectionView>
      {#snippet action(save, busy, label)}
        <button class="link press" disabled={busy} onclick={save}>{label}</button>
      {/snippet}
    </RoomSelectionView>
    <div class="grid">
      <div class="side">
        <section class="panel">
          <div class="ph">
            <h2>{t('Сейчас')}</h2>
            <button class="link" onclick={() => router.go('friends')}>{t('Все друзья')}</button>
          </div>
          {#if playing.length}
            <ul class="now" use:cascade={playing.map((f) => f.user.username).join('|')}>
              {#each playing as f (f.user.username)}
                <li>
                  <button class="line press" onclick={() => join(f)} title={t('Слушать вместе с {name} с той же секунды', { name: f.user.display_name })}>
                    <Cover url={f.now_playing?.cover_url ?? null} size={44} />
                    <span class="meta">
                      <b>{f.user.display_name}</b>
                      <small>{f.now_playing?.title} · {f.now_playing?.artist}</small>
                    </span>
                    <span class="eq" aria-hidden="true"><i></i><i></i><i></i></span>
                  </button>
                </li>
              {/each}
            </ul>
          {:else}
            <p class="quiet">{t('Из друзей сейчас никто не слушает. Или прячет, что играет.')}</p>
          {/if}
        </section>

        <section class="panel">
          <div class="ph">
            <h2>{t('Чаты')}</h2>
            <button class="link" onclick={() => router.go('social', 'chat')}>{t('Все сообщения')}</button>
          </div>
          {#if groups.chats.length || chats.length}
            <ul class="chats" use:cascade>
              <!-- групповые чаты (COMMUNITY Э4) — сверху: «Общий», «Deep» (с подпиской) -->
              {#each groups.chats as g (g.id)}
                {@const last = groupLast.get(g.id) ?? g.last}
                {@const unread = groups.unreadOf(g.id, me)}
                <li>
                  <button class="line" onclick={() => openChat(threadOf(g.id))}>
                    <span class="grp" aria-hidden="true"><Icon name="world" size={18} /></span>
                    <span class="meta">
                      <b>{t(GROUP_TITLES[g.id])}</b>
                      <small><ChatPreviewLine message={last ?? null} prefix={last ? `${last.from === me ? t('Ты') : (groups.authors.get(last.from)?.display_name ?? last.from)}: ` : ''} /></small>
                    </span>
                    {#if unread}<span class="badge" title={t('Непрочитанные')}>{unread}</span>{/if}
                  </button>
                </li>
              {/each}
              {#each chats as c (c.th.id)}
                <li>
                  <button class="line" onclick={() => openChat(c.th.id)}>
                    <UserFace url={null} name={nameOf(c.th.peer ?? '?')} size={40} />
                    <span class="meta">
                      <b>{c.th.room_id ? t('Чат комнаты') : nameOf(c.th.peer ?? '')}</b>
                      <small><ChatPreviewLine message={c.last} /></small>
                    </span>
                    {#if c.unread}<span class="badge" title={t('Непрочитанные')}>{c.unread}</span>{/if}
                  </button>
                </li>
              {/each}
            </ul>
          {:else}
            <p class="quiet">{t('Открой профиль друга и нажми «Написать». Там же можно кинуть трек.')}</p>
          {/if}
        </section>
      </div>

      <section class="panel listeners">
        <div class="ph">
          <h2>{t('Слушатели')}</h2>
          <small class="when">{t('по часам музыки')}</small>
        </div>
        <div class="filters">
          <div class="seg" role="radiogroup" aria-label={t('Период')} use:indicator={{ key: period, kind: 'pill' }}>
            {#each PERIODS as p (p)}
              <button class:on={period === p} role="radio" aria-checked={period === p} onclick={() => (period = p)}>{t(PERIOD_LABEL[p])}</button>
            {/each}
          </div>
          <div class="seg" role="radiogroup" aria-label={t('Кто')} use:indicator={{ key: scope, kind: 'pill' }}>
            {#each SCOPES as s (s)}
              <button class:on={scope === s} role="radio" aria-checked={scope === s} onclick={() => (scope = s)}>{t(SCOPE_LABEL[s])}</button>
            {/each}
          </div>
        </div>
        {#if rows.length}
          <ol class="table" use:cascade={`${period}|${scope}|${limit}`}>
            {#each rows as r (r.user.username)}
              <li class:mine={r.user.username === me}>
                <button class="lrow" style:--share={share(r.hours, top)} onclick={() => router.go('user', r.user.username)}>
                  <span class="pos" class:podium={r.pos <= 3}>{r.pos}</span>
                  <UserFace url={r.user.avatar_url} name={r.user.display_name} size={32} />
                  <span class="who">
                    {#if r.user.nick}
                      <Nick text={r.user.display_name} size={14} font={r.user.nick.font} effect={r.user.nick.effect} color={r.user.nick.color} color2={r.user.nick.color2} />
                    {:else}
                      <b>{r.user.display_name}</b>
                    {/if}
                    {#if r.user.deep}<span class="deep" title="Sonar Deep">Deep</span>{/if}
                  </span>
                  <span class="nums"><b>{hours(r.hours)}</b><small>{plays(r.plays)}</small></span>
                </button>
              </li>
            {/each}
          </ol>
          {#if footer}
            <div class="own">
              <span class="pos">{footer.pos}</span>
              <span class="who"><b>{t('Ты')}</b></span>
              <span class="nums"><b>{hours(footer.hours)}</b><small>{plays(footer.plays)}</small></span>
            </div>
          {/if}
          {#if (shown?.data?.items.length ?? 0) >= TOP && !more}
            <button class="link more" onclick={() => (more = true)}>{t('Показать до {n}', { n: TOP_MORE })}</button>
          {/if}
        {:else if shown?.failed}
          <p class="quiet" role="status">{t(shownSonarFailure(shown.issue || SONAR_REQUEST_FAILED))}</p>
          <button class="link more" onclick={() => community.loadListeners(period, scope, limit)}>{t('Повторить')}</button>
        {:else if shown}
          <p class="quiet">{scope === 'friends' ? t('Друзья за этот период ничего не слушали. Или прячут статистику.') : t('За этот период пусто.')}</p>
        {:else}
          <div class="sk-list" aria-busy="true">{#each { length: 5 } as _, i (i)}<span class="sk-row skel"></span>{/each}</div>
        {/if}
      </section>
    </div>

    <SonarCharts flush />

    <section class="block">
      <h2>{t('Популярные плейлисты')}</h2>
      {#if community.playlists?.length}
        <div class="lists" use:cascade>
          {#each community.playlists as p (p.code)}
            <button class="list press" onclick={() => router.go('shared', p.code)}>
              <span class="collage" class:one={p.covers.length < 4}>
                {#each (p.covers.length >= 4 ? p.covers : p.covers.slice(0, 1)) as c, i (i)}<Cover url={c} size={p.covers.length >= 4 ? 64 : 128} radius="0" />{/each}
                {#if !p.covers.length}<Icon name={p.kind === 'album' ? 'disc' : 'playlist'} size={32} />{/if}
              </span>
              <b>{p.title}</b>
              <small>{p.owner ? `@${p.owner.username} · ` : ''}{p.track_count} {tn(p.track_count, ['трек', 'трека', 'треков'])}</small>
              {#if p.saves || p.opens}<small class="stat">{t('открыли {o} · сохранили {s}', { o: p.opens, s: p.saves })}</small>{/if}
            </button>
          {/each}
        </div>
      {:else if community.playlistIssue}
        <p class="quiet" role="status">{t(shownSonarFailure(community.playlistIssue))}</p>
        <button class="link more" onclick={() => community.loadPlaylists()}>{t('Повторить')}</button>
      {:else}
        <p class="quiet" role="status">{community.playlists ? t('Пока пусто') : t('Загружаю…')}</p>
      {/if}
    </section>
  {/if}
</div>

<style>
  .community {
    display: flex;
    flex-direction: column;
    gap: var(--section-gap, var(--sp-7));
  }
  .head .ph {
    flex-wrap: wrap;
    margin-bottom: 0;
  }
  .head .link {
    min-height: 32px;
    color: var(--text);
  }
  .head h1 {
    margin: 0;
    font-size: calc(var(--fs-h1) * var(--fs, 1));
    letter-spacing: -0.02em;
  }
  .head p {
    margin: var(--sp-1) 0 0;
    color: var(--text-3);
  }
  h2 {
    margin: 0;
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  .block h2 {
    margin-bottom: var(--head-gap, var(--sp-3));
  }
  .grid {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
    gap: var(--sp-5);
    align-items: start;
  }
  @media (max-width: 1099px) {
    .grid {
      grid-template-columns: minmax(0, 1fr);
    }
  }
  .side {
    display: flex;
    flex-direction: column;
    gap: var(--sp-5);
    min-width: 0;
  }
  .panel {
    padding: var(--sp-4);
    border-radius: var(--radius-xl);
    background: var(--plate);
    min-width: 0;
  }
  .ph {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: var(--sp-3);
    margin-bottom: var(--sp-3);
  }
  .link {
    color: var(--text-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-weight: 600;
  }
  .link:hover {
    color: var(--text);
  }
  .when {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .sk-list {
    display: grid;
    gap: var(--sp-1);
  }
  .sk-row {
    height: 48px;
    border-radius: var(--radius-l);
  }
  .quiet {
    margin: 0;
    color: var(--text-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    line-height: 1.5;
  }
  ul,
  ol {
    margin: 0;
    padding: 0;
    list-style: none;
    display: grid;
    /* колонка не шире карточки: иначе длинное превью чата («Общий») растягивает строку и вылезает за край */
    grid-template-columns: minmax(0, 1fr);
    gap: var(--sp-1);
  }
  .line {
    width: 100%;
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .line:hover,
  .lrow:hover {
    background: var(--hover);
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  /* «играет сейчас» — три живые полоски цвета темы */
  .eq {
    display: flex;
    align-items: flex-end;
    gap: calc(var(--sp-1) / 2);
    height: var(--sp-4);
  }
  .eq i {
    width: calc(var(--sp-1) - 1px);
    border-radius: var(--sp-1);
    background: var(--accent);
    animation: eq 1.1s var(--ease) infinite alternate;
  }
  .eq i:nth-child(2) {
    animation-delay: -0.4s;
  }
  .eq i:nth-child(3) {
    animation-delay: -0.8s;
  }
  @keyframes eq {
    from {
      height: 25%;
    }
    to {
      height: 100%;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .eq i {
      animation: none;
      height: 60%;
    }
  }
  .grp {
    flex: none;
    display: grid;
    place-items: center;
    width: var(--ctl-m);
    height: var(--ctl-m);
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 22%, var(--surface-1));
    color: var(--accent);
  }
  .badge {
    min-width: var(--sp-5);
    padding: 0 var(--sp-1);
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 700;
    text-align: center;
  }

  /* ---- слушатели ---- */
  .filters {
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
    margin-bottom: var(--sp-3);
  }
  .seg {
    position: relative;
    display: flex;
    padding: 2px;
    border-radius: 999px;
    background: var(--surface-1);
  }
  .seg :global(.tab-ind.pill) {
    background: var(--hover);
  }
  .seg button {
    height: calc(var(--ctl-s) - 4px);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    color: var(--text-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-weight: 600;
    transition: color var(--fast) var(--ease);
  }
  .seg button.on {
    color: var(--text);
  }
  .lrow,
  .own {
    position: relative;
    width: 100%;
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    text-align: left;
    isolation: isolate;
    transition: background var(--fast) var(--ease);
  }
  /* плашка строки — всегда целиком, со своим скруглением */
  .lrow::before {
    content: '';
    position: absolute;
    inset: 0;
    z-index: -1;
    border-radius: inherit;
    background: color-mix(in srgb, var(--accent) 6%, transparent);
  }
  /* доля часов от лидера — отдельная тонкая полоса внизу строки: скруглена со всех сторон, у короткой долей
     ширина не меньше двух радиусов (3px при высоте 3px), поэтому не обрезается и не становится квадратной */
  .lrow::after {
    content: '';
    position: absolute;
    left: var(--sp-2);
    bottom: 3px;
    z-index: -1;
    width: calc((100% - 2 * var(--sp-2)) * var(--share));
    min-width: 3px;
    height: 3px;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 55%, transparent);
    transition: width var(--normal) var(--ease);
  }
  .mine .lrow {
    outline: 1px solid color-mix(in srgb, var(--accent) 45%, transparent);
  }
  .pos {
    width: var(--sp-5);
    color: var(--text-3);
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    text-align: right;
  }
  .pos.podium {
    color: var(--accent);
  }
  .who {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }
  .who b {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .deep {
    padding: 0 var(--sp-1);
    border-radius: var(--radius-s);
    border: 1px solid color-mix(in srgb, var(--accent) 50%, transparent);
    color: var(--accent);
    font-size: calc(var(--fs-meta) * 0.9 * var(--fs, 1));
    font-weight: 700;
  }
  .nums {
    display: flex;
    flex-direction: column;
    align-items: flex-end;
    font-variant-numeric: tabular-nums;
  }
  .nums b {
    font-size: calc(var(--fs-1) * var(--fs, 1));
  }
  .nums small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  /* своя строка внизу — отделена чертой, всегда видна */
  .own {
    margin-top: var(--sp-2);
    border-top: 1px dashed var(--card-line);
    border-radius: 0 0 var(--radius-l) var(--radius-l);
    padding-top: var(--sp-3);
  }
  .more {
    margin-top: var(--sp-2);
  }

  /* ---- популярные плейлисты ---- */
  .lists {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(var(--card-w), 1fr));
    gap: var(--sp-4);
  }
  .list {
    display: flex;
    flex-direction: column;
    gap: var(--sp-1);
    min-width: 0;
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .list:hover {
    background: var(--hover);
  }
  .collage {
    display: grid;
    grid-template-columns: 1fr 1fr;
    aspect-ratio: 1;
    margin-bottom: var(--sp-1);
    border-radius: var(--radius-l);
    overflow: hidden;
    background: var(--plate);
    place-items: center;
  }
  .collage.one {
    grid-template-columns: 1fr;
  }
  .collage :global(img),
  .collage :global(.cover) {
    width: 100% !important;
    height: 100% !important;
  }
  .list b,
  .list small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .list small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .stat {
    color: var(--text-3);
  }
</style>
