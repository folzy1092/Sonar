<script lang="ts">
  import { shownSonarFailure } from '../lib/sonar-route.svelte'
  // «Друзья» (этап 4, API.md «Друзья»): входящие заявки, поиск по @нику, список друзей, отправленные.
  // Открывается из Ctrl+K, с Главной («Все друзья») и из Аккаунт → Приватность.
  import { untrack } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import { onSocialChange } from '../lib/social-change'
  import { friends } from '../lib/friends.svelte'
  import { cleanNick, type Member } from '../lib/friends-core'
  import { account } from '../lib/account.svelte'
  import { sonarFailureKey } from '../lib/sonar-connection'
  import { errorText } from '../lib/api'
  import { toast } from '../lib/toast.svelte'
  import { router } from '../app/router.svelte'
  import { cascade } from '../lib/cascade'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import Cover from '../components/Cover.svelte'
  import ReactRow from '../components/ReactRow.svelte'
  import { inbox } from '../lib/inbox.svelte'
  import { recent, type InboxAnswer } from '../lib/inbox-core'
  import { NOW_EVERY_MS } from '../lib/friends.svelte'

  let query = $state('')
  let found = $state<(Member & { blocked?: boolean })[]>([])
  let searching = $state(false)
  let searchError = $state('')
  let timer: ReturnType<typeof setTimeout> | undefined

  // `untrack`: `inbox.load` читает и пишет `inbox.items` — без него эффект перезапускается на каждый ответ
  $effect(() => {
    void account.sessionGeneration
    if (!account.signedIn || offline.on) return
    untrack(() => {
      void friends.refresh()
      void inbox.load()
    })
  })

  // что играет у друзей — для ряда реакций (PACK_2 §12); в офлайне и без входа не спрашиваем
  $effect(() => {
    if (!account.signedIn || offline.on) return
    void friends.loadNow()
    const id = setInterval(() => document.visibilityState === 'visible' && void friends.loadNow(), NOW_EVERY_MS)
    return () => clearInterval(id)
  })
  const playing = $derived(new Map(friends.now.filter((f) => f.now_playing).map((f) => [f.user.username, f.now_playing!])))

  /** «Предложили мне» за 7 дней (PACK_2 §13): новые сверху. */
  const suggested = $derived(recent(inbox.items, inbox.clock).filter((i) => i.kind === 'suggestion'))
  const answerText = (a: InboxAnswer) => (a === 'next' ? t('Играет следом') : a === 'queue' ? t('В очереди') : t('Не надо'))

  let revision = $state(0)
  $effect(() => onSocialChange(() => { revision++ }))
  $effect(() => {
    void account.sessionGeneration
    void account.user?.id
    void account.server
    void revision
    sent = new Set()
    busy = new Set()
  })
  let searchRetry = $state(0)
  $effect(() => {
    void searchRetry
    let live = true
    const q = cleanNick(query)
    const current = captureSearch()
    found = []
    searching = false
    clearTimeout(timer)
    searchError = ''
    if (!account.signedIn || offline.on || q.length < 2) {
      found = []
      return
    }
    searching = true
    timer = setTimeout(() => {
      // ответ на устаревший запрос (дописали ник, пока шёл первый) не перетирает свежий
      friends
        .search(q)
        .then((r) => live && current() && cleanNick(query) === q && (found = r))
        .catch((e) => {
          if (!live || !current() || cleanNick(query) !== q) return
          found = []
          searchError = sonarFailureKey(e)
        })
        .finally(() => live && current() && cleanNick(query) === q && (searching = false))
    }, 250)
    return () => { live = false; clearTimeout(timer) }
  })

  /** Кому уже не нужна кнопка «Добавить»: друзья, отправленные, только что отправленные. */
  let sent = $state<Set<string>>(new Set())
  let busy = $state<Set<string>>(new Set())
  const known = $derived(new Set([...(friends.list ?? []).map((f) => f.username), ...friends.outgoing.map((r) => r.user.username), ...sent]))

  function captureSearch() {
    const generation = account.sessionGeneration, id = account.user?.id, server = account.server, rev = revision
    return () => account.signedIn && !offline.on && generation === account.sessionGeneration
      && id === account.user?.id && server === account.server && rev === revision
  }

  async function add(username: string) {
    const current = captureSearch()
    if (busy.has(username)) return
    busy = new Set([...busy, username])
    try {
      await friends.send(username)
      if (!current()) return
      sent = new Set([...sent, username])
      toast.show(t('Заявка отправлена'))
    } catch (e) {
      if (current()) toast.show(errorText(e))
    } finally {
      if (current()) busy = new Set([...busy].filter((u) => u !== username))
    }
  }

  async function act(run: () => Promise<unknown>, done?: string) {
    try {
      await run()
      if (done) toast.show(done)
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  const open = (u: string) => router.go('user', u)
</script>

{#snippet person(m: Member, meta?: string, listening = false)}
  <button class="who" onclick={() => open(m.username)}>
    {#if m.avatar_url}<img src={offline.src(m.avatar_url, 40)} alt="" draggable="false" />{:else}<span class="ph">{(m.display_name || m.username)[0]?.toUpperCase()}</span>{/if}
    <span class="name">
      <b>{m.display_name || m.username}</b>
      <small>@{m.username}{#if meta}{' · '}{#if listening}<span class="now-icon" role="img" aria-label={t('Сейчас слушает')}><Icon name="music" size={13} /></span>{/if}{meta}{/if}</small>
    </span>
  </button>
{/snippet}

<div class="page">
  <h1>{t('Друзья')}</h1>

  {#if offline.on}
    <EmptyState icon="wifiOff" title={t('Офлайн-режим')} text={t('Друзья живут на сервере: выключи офлайн-режим, чтобы их увидеть.')} />
  {:else if !account.signedIn}
    <EmptyState icon="group" title={t('Войди в аккаунт Sonar')} text={t('Друзья живут на сервере: без входа их не увидеть.')} />
  {:else}
    <label class="find">
      <Icon name="search" size={16} />
      <input placeholder={t('Найти по @нику')} bind:value={query} spellcheck="false" />
    </label>
    {#if cleanNick(query).length >= 2}
      <ul class="list" use:cascade={found.map((m) => m.username).join('|')}>
        {#each found as m (m.username)}
          <li>
            {@render person(m)}
            {#if m.blocked}
              <button class="pill" onclick={() => open(m.username)}>{t('Разблокировать')}</button>
            {:else if known.has(m.username)}
              <span class="sent">{(friends.list ?? []).some((f) => f.username === m.username) ? t('В друзьях') : t('Запрос отправлен')}</span>
            {:else}
              <button class="pill primary" disabled={busy.has(m.username)} onclick={() => add(m.username)}>{t('Добавить')}</button>
            {/if}
          </li>
        {:else}
          <li class="none">
            <span role="status">{searching ? t('Ищу…') : searchError ? t(shownSonarFailure(searchError)) : t('Никого не нашлось')}</span>
            {#if searchError}<button class="pill" onclick={() => searchRetry++}>{t('Повторить')}</button>{/if}
          </li>
        {/each}
      </ul>
    {/if}

    {#if friends.incoming.length}
      <h2>{t('Заявки')} <span class="count">{friends.incoming.length}</span></h2>
      <ul class="list" use:cascade>
        {#each friends.incoming as r (r.id)}
          <li>
            {@render person(r.user)}
            <button class="pill primary" onclick={() => act(() => friends.accept(r.id), t('Теперь вы друзья'))}>{t('Принять')}</button>
            <button class="pill" onclick={() => act(() => friends.decline(r.id))}>{t('Отклонить')}</button>
          </li>
        {/each}
      </ul>
    {/if}

    <h2>{t('Мои друзья')} {#if friends.list?.length}<span class="count">{friends.list.length}</span>{/if}</h2>
    {#if friends.trouble === 'error'}
      <p class="none" role="status">{t(shownSonarFailure(friends.listIssue))}
        <button class="pill" onclick={() => friends.refresh()}>{t('Повторить')}</button>
      </p>
    {/if}
    {#if friends.list === null}
      {#if friends.trouble !== 'error'}<p class="none" role="status">{t('Загружаю…')}</p>{/if}
    {:else if !friends.list.length}
      <p class="none">{t('Пока никого. Найди друга по @нику выше — он получит заявку в боте.')}</p>
    {:else}
      <ul class="list" use:cascade>
        {#each friends.list as f (f.username)}
          {@const np = playing.get(f.username)}
          <li>
            {@render person(f, np ? `${np.title} — ${np.artist}` : undefined, !!np)}
            {#if np}<ReactRow username={f.username} track={np} />{/if}
          </li>
        {/each}
      </ul>
    {/if}

    {#if suggested.length}
      <h2>{t('Предложили мне')}</h2>
      <ul class="list" use:cascade>
        {#each suggested as i (i.id)}
          {#if i.track}
            <li>
              <Cover url={i.track.cover_url} size={40} source={i.track.ref} />
              <span class="name grow">
                <b>{i.track.title} — {i.track.artist}</b>
                <small>{t('{name} предлагает', { name: i.from.display_name || '@' + i.from.username })}</small>
              </span>
              {#if i.answer}
                <span class="sent">{answerText(i.answer)}</span>
              {:else}
                <button class="pill primary" disabled={inbox.answering.has(i.id)} onclick={() => inbox.answer(i, 'next')}>{t('Играть следом')}</button>
                <button class="pill" disabled={inbox.answering.has(i.id)} onclick={() => inbox.answer(i, 'queue')}>{t('В очередь')}</button>
                <button class="pill" disabled={inbox.answering.has(i.id)} onclick={() => inbox.answer(i, 'no')}>{t('Не надо')}</button>
              {/if}
            </li>
          {/if}
        {/each}
      </ul>
    {/if}

    {#if friends.outgoing.length}
      <h2>{t('Отправленные')}</h2>
      <ul class="list" use:cascade>
        {#each friends.outgoing as r (r.id)}
          <li>
            {@render person(r.user, t('ждёт ответа'))}
            <button class="pill" onclick={() => act(() => friends.decline(r.id))}>{t('Отозвать')}</button>
          </li>
        {/each}
      </ul>
    {/if}
  {/if}
</div>

<style>
  .page {
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
    padding-top: 34px;
    max-width: 760px;
  }
  h1 {
    margin: 0 0 var(--sp-2);
    font-size: calc(var(--fs-h1) * var(--fs, 1));
  }
  h2 {
    margin: var(--sp-4) 0 0;
    font-size: calc(var(--fs-sub) * var(--fs, 1));
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }
  .count {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .find {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    height: var(--ctl-m);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-3);
  }
  .find:focus-within {
    border-color: var(--accent);
  }
  .find input {
    flex: 1;
    min-width: 0;
    border: 0;
    outline: 0;
    background: none;
    color: var(--text);
    font: inherit;
  }
  .list {
    margin: 0;
    padding: 0;
    list-style: none;
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: var(--sp-1);
  }
  .list li {
    min-width: 0;
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    padding: var(--sp-1) 0;
  }
  .who {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-1);
    border-radius: var(--radius-s);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .who:hover {
    background: var(--hover);
  }
  .who img,
  .ph {
    width: var(--ctl-m);
    height: var(--ctl-m);
    border-radius: 50%;
    object-fit: cover;
    flex: none;
  }
  .ph {
    display: grid;
    place-items: center;
    background: var(--plate);
    color: var(--text-2);
    font-weight: 700;
  }
  .name {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .name b,
  .name small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .name small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .now-icon { display: inline-flex; vertical-align: middle; margin-inline: 2px 4px; }
  .pill {
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
    font-weight: 600;
    white-space: nowrap;
    transition: background var(--fast) var(--ease);
  }
  .pill:hover {
    background: var(--hover);
    color: var(--text);
  }
  .pill.primary {
    background: var(--accent);
    border-color: transparent;
    color: var(--accent-ink);
  }
  .none {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    margin: 0;
  }
  .sent {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .pill:disabled {
    opacity: 0.6;
  }
  .grow {
    flex: 1;
  }
</style>
