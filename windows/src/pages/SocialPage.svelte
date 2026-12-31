<script lang="ts">
  import RoomSelectionView from '../lib/rooms/RoomSelectionView.svelte'
  import { shownSonarFailure } from '../lib/sonar-route.svelte'
  import { tick, untrack } from 'svelte'
  // «Сообщество» — комнаты совместного прослушивания и личные сообщения (docs/ROOMS.md, docs/DM.md).
  // Комната живая: состояние и права — на сервере (`lib/rooms/room-live`), плеер идёт под якорь комнаты
  // (`room-sync` / `room-playback`); сообщения — `dm-live` и `groups-live`. Без входа и в офлайне — только подсказка.
  import Icon from '../components/Icon.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import RoomView from './social/RoomView.svelte'
  import RoomPassword from './social/RoomPassword.svelte'
  import RoomStart from './social/RoomStart.svelte'
  import type { RoomSeed } from '../lib/rooms/room-seed'
  import ChatView from './social/ChatView.svelte'
  import { api, type ListTrack } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { indicator } from '../lib/indicator'
  import { friends } from '../lib/friends.svelte'
  import { mySubscription } from '../lib/my-subscription.svelte'
  import { account } from '../lib/account.svelte'
  import { roomLive, roomCapacity, roomLabel } from '../lib/rooms/room-live.svelte'
  import { offline } from '../lib/offline.svelte'
  import { router } from '../app/router.svelte'
  import { dmLive } from '../lib/dm/dm-live.svelte'
  import { groups } from '../lib/groups/groups-live.svelte'
  import { chatOf, GROUP_TITLES, groupThread, isGroupThread, lockOf, type GroupId } from '../lib/groups/groups-core'
  import { invoke } from '@tauri-apps/api/core'
  import { lang } from '../lib/i18n.svelte'
  import { POLL_MS } from '../lib/dm/dm-live.svelte'

  type Tab = 'room' | 'chat'
  // Маршрут всегда совпадает с вкладкой. «Открыть комнату» работает и после перехода из неё в чат.
  const tab = $derived<Tab>(router.param === 'chat' ? 'chat' : 'room')
  /** Любимые — для карточек треков, приложенных к сообщениям. */
  let tracks = $state<ListTrack[]>([])

  const byRef = $derived(new Map(tracks.map((tr) => [tr.ref, tr])))
  const room = $derived(roomLive.room)
  const names = $derived(new Map((room?.members ?? []).map((m) => [m.username, m.display_name ?? m.username])))
  const roomTitle = $derived(room ? roomLabel(room) : t('Моя комната'))
  const capacity = $derived(room ? roomCapacity(roomLive.limit, room.members.length, room.host === roomLive.me && mySubscription().deep) : roomLive.limit.free)
  /** Друзья, которых ещё нет в комнате. */
  const invitable = $derived((friends.list ?? []).filter((f) => !room?.members.some((m) => m.username === f.username)))

  void api
    .favorites()
    .catch(() => [] as ListTrack[])
    .then((list) => (tracks = list.filter((tr) => tr.available)))

  $effect(() => {
    if (!roomLive.usable) return
    roomLive.start()
    untrack(() => void friends.refresh())
    return () => roomLive.stop()
  })

  let draftOpen = $state(untrack(() => router.param === 'create'))
  let chatView = $state<ReturnType<typeof ChatView>>()
  let opener = $state<HTMLButtonElement>()
  function openRoom() {
    chatView?.rememberPosition()
    const thread = dmLive.threads.find(th => th.id === dmLive.active && th.peer)
    if (tab === 'chat' && thread) router.roomFromChat(thread.id, account.sessionGeneration)
    else router.go('social', 'room')
  }

  function createRoom() {
    draftOpen = true
  }
  function cancelRoom() {
    if (roomLive.busy) return
    draftOpen = false
    void tick().then(() => opener?.focus({ preventScroll: true }))
  }
  function escapeRoom(e: KeyboardEvent) {
    if (draftOpen && e.key === 'Escape') {
      e.preventDefault()
      e.stopImmediatePropagation()
      cancelRoom()
    }
  }
  async function submitRoom(seed: RoomSeed) {
    if (await roomLive.create([], seed)) draftOpen = false
  }
  $effect(() => {
    if (tab !== 'room' || !roomLive.usable || room || roomLive.entryId) draftOpen = false
  })

  $effect(() => {
    if (!dmLive.usable) return
    void dmLive.start()
    return () => dmLive.stop()
  })
  // выбрали другой тред — его ленту целиком (остальные держим последним сообщением); групповой — своей лентой
  $effect(() => {
    const id = dmLive.active
    if (!id || !dmLive.usable) return
    untrack(() => void (isGroupThread(id) ? groups.loadChat(chatOf(id) as GroupId) : dmLive.loadThread(id)))
  })
  $effect(() => {
    if (dmLive.usable) untrack(() => void groups.load())
  })
  // ничего не выбрано (нет личных) или выбранный групповой пропал (кончилась подписка на «Deep») — первый из списка
  $effect(() => {
    const id = dmLive.active
    const ids = allThreads.map((th) => th.id)
    if (!ids.length || (id && ids.includes(id))) return
    if (id && !isGroupThread(id) && !groups.state) return // личные ещё грузятся
    untrack(() => (dmLive.active = ids[0]))
  })
  // мут кончился — список заново (вернётся поле ввода)
  $effect(() => {
    const until = groups.state?.muted ? groups.state.muted_until : null
    if (!until || until <= Date.now()) return
    const timer = setTimeout(() => void groups.load(), Math.min(until - Date.now() + 1000, 2 ** 31 - 1))
    return () => clearTimeout(timer)
  })
  // нет живого соединения — групповые тоже опросом (ЛС опрашивает dmLive.start)
  $effect(() => {
    if (!dmLive.usable) return
    const timer = setInterval(async () => {
      if (await invoke<boolean>('live_connected').catch(() => false)) return
      void groups.load()
      if (isGroupThread(dmLive.active)) void groups.loadChat(chatOf(dmLive.active) as GroupId)
    }, POLL_MS)
    return () => clearInterval(timer)
  })

  // Групповые чаты (COMMUNITY Э4) — сверху списка, потом личные; лента и отправка — своим хранилищем
  const allThreads = $derived([...groups.chats.map(groupThread), ...dmLive.threads])
  const allMessages = $derived([...groups.messages, ...dmLive.messages])
  const allNames = $derived.by(() => {
    const m = new Map(dmLive.names)
    for (const [u, a] of groups.authors) if (!m.has(u)) m.set(u, a.display_name)
    return m
  })
  const groupTitle = (id: string) => (isGroupThread(id) ? t(GROUP_TITLES[chatOf(id) as GroupId] ?? 'Общий') : null)
  function groupLock(id: string): string | null {
    if (!isGroupThread(id) || !groups.state) return null
    const lock = lockOf(groups.chats.find((c) => c.id === chatOf(id)), groups.state, Date.now())
    if (!lock) return null
    // местные дата и время: мут бывает на минуты
    const when = lock.until ? new Date(lock.until).toLocaleString(lang(), { day: 'numeric', month: 'long', hour: '2-digit', minute: '2-digit' }) : ''
    return lock.until ? t('Ты в муте в чатах до {date}', { date: when }) : t('Ты в муте в чатах')
  }
  const unreadOf = (id: string) => (isGroupThread(id) ? groups.unreadOf(chatOf(id) as GroupId, dmLive.me) : dmLive.unreadOf(id))
</script>

<svelte:window onkeydowncapture={escapeRoom} />

<div class="social">
  <div class="head">
    <button class="ghost" onclick={() => router.go('community')}>
      <Icon name="chevronLeft" size={16} />{t('Сообщество')}
    </button>
    <div class="chips" role="tablist" aria-label={t('Сообщество')} use:indicator={{ key: tab, kind: 'pill' }}>
      {#each [['room', 'Комната'], ['chat', 'Сообщения']] as const as [id, label] (id)}
        <button class="chip" class:on={tab === id} role="tab" aria-selected={tab === id} onclick={() => { if (tab !== id) id === 'room' ? openRoom() : router.go('social', id) }}>{t(label)}</button>
      {/each}
    </div>
  </div>

  <RoomSelectionView>
    {#snippet action(save, busy, label)}
      <button class="primary press" disabled={busy} onclick={save}>{label}</button>
    {/snippet}
  </RoomSelectionView>
  {#if !roomLive.usable}
    <EmptyState
      icon="group"
      title={offline.on ? t('Офлайн: сообщество недоступно') : t('Нужен вход в аккаунт')}
      text={offline.on ? t('Выключи офлайн-режим, чтобы слушать вместе и переписываться.') : t('Войди в аккаунт Sonar: комнаты и сообщения живут на сервере.')}
    />
  {:else if tab === 'room'}
    {#each (roomLive.entryId ? [] : roomLive.invites) as invite (invite.room_id)}
      <div class="bar">
        <span class="badge"><Icon name="group" size={18} /></span>
        <span class="text">
          <b>{t('{name} зовёт тебя в комнату', { name: invite.from })}</b>
          <small>{t('Войдёшь — у вас будет общая очередь, играет у всех одновременно.')}</small>
        </span>
        <span class="actions">
          <button class="ghost" onclick={() => roomLive.decline(invite.room_id)}>{t('Не сейчас')}</button>
          <button class="primary press" onclick={() => roomLive.accept(invite.room_id)}>{t('Войти')}</button>
        </span>
      </div>
    {/each}
    {#if room}
      {#key `${account.sessionGeneration}:${room.id}`}
        <RoomView
          {room}
          viewer={roomLive.me}
          byRef={roomLive.tracks}
          displayByRef={roomLive.displayTracks}
          {names}
          title={roomTitle}
          {capacity}
          friends={invitable}
          inviting={roomLive.inviting}
          invited={roomLive.invited}
          suggestions={roomLive.suggestions}
          serverNow={() => roomLive.now()}
          onop={(op) => roomLive.op(op)}
          localPaused={roomLive.localPaused}
          ontoggle={() => roomLive.transport('toggle')}
          onleave={() => roomLive.op({ type: 'leave' })}
          onresync={() => roomLive.resyncNow()}
          oninvite={(u, name) => roomLive.invite(u, name)}
          onsuggestion={(s, toQueue) => roomLive.resolveSuggestion(s, toQueue)}
        />
      {/key}
    {:else if roomLive.entryId}
      {#key `${account.sessionGeneration}:${roomLive.entryId}`}
        {@const id = roomLive.entryId}
        <RoomPassword label={t('Пароль комнаты')} busy={roomLive.busy}
          send={(password) => roomLive.enterWithPassword(id, password)} cancel={() => roomLive.cancelEntry()}>
          {#snippet actions(blocked)}
            <button type="button" class="ghost" disabled={roomLive.busy} onclick={() => roomLive.cancelEntry()}>{t('Отмена')}</button>
            <button class="primary press" disabled={blocked}>{t('Войти')}</button>
          {/snippet}
        </RoomPassword>
      {/key}
    {:else if !roomLive.loaded}
      <p class="loading">{roomLive.loadFailed ? t(shownSonarFailure(roomLive.loadIssue)) : t('Загружаю…')}</p>
    {:else}
      <EmptyState icon="group" title={t('Своей комнаты пока нет')} text={t('Создай комнату и позови друзей: очередь общая, играет у всех в одно время.')} />
      {#if draftOpen}
        <RoomStart busy={roomLive.busy} send={submitRoom} cancel={cancelRoom}>
          {#snippet actions(submit, blocked)}
            <button class="ghost" disabled={roomLive.busy} onclick={cancelRoom}>{t('Отмена')}</button>
            <button class="primary press" disabled={blocked} onclick={submit}>
              <Icon name="plus" size={16} />{roomLive.busy ? t('Загружаю…') : t('Создать комнату')}
            </button>
          {/snippet}
        </RoomStart>
      {:else}
        <button class="primary press create" bind:this={opener} disabled={roomLive.busy} onclick={createRoom}><Icon name="plus" size={16} />{t('Создать комнату')}</button>
      {/if}
    {/if}
  {:else if !dmLive.loaded}
    <p class="loading">{dmLive.loadFailed ? t(shownSonarFailure(dmLive.loadIssue)) : t('Загружаю…')}</p>
  {:else if !allThreads.length}
    <EmptyState icon="group" title={t('Сообщений пока нет')} text={t('Открой профиль друга и нажми «Написать». Там же можно кинуть трек.')} />
  {:else}
    <ChatView
      bind:this={chatView}
      chat={{ threads: allThreads, messages: allMessages }}
      me={dmLive.me}
      names={allNames}
      {byRef}
      bind:active={dmLive.active}
      titleOf={groupTitle}
      lockOf={groupLock}
      {unreadOf}
      onsend={(m) => (isGroupThread(m.thread_id) ? groups.send(m) : dmLive.send(m))}
      onreplace={(m) => (isGroupThread(m.thread_id) ? groups.replace(m) : dmLive.replace(m))}
      onread={(id) => { if (isGroupThread(id)) void groups.read(chatOf(id) as GroupId) }}
      hasOlder={(id) => !isGroupThread(id) && dmLive.hasOlder(id)}
      onolder={(id) => dmLive.loadThread(id, true)}
      onopenroom={openRoom}
    />
    <p class="e2e">{t('Сообщения не защищены сквозным шифрованием: сервер видит текст и хранит его 30 дней.')}</p>
  {/if}
</div>

<style>
  .social {
    display: flex;
    flex-direction: column;
    gap: 20px;
    padding-top: 34px;
    min-height: 100%;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 14px;
    padding: 12px 14px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
  }
  .badge {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 18%, transparent);
    color: var(--accent);
  }
  .text {
    display: flex;
    flex-direction: column;
    gap: 1px;
    min-width: 0;
    flex: 1;
  }
  .text b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 600;
  }
  .text small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 8px;
  }
  .ghost {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 36px;
    padding: 0 14px;
    border-radius: 10px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
  }
  .primary {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 36px;
    padding: 0 16px;
    border-radius: 10px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
  }
  .primary:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .create {
    align-self: center;
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 12px;
  }
  .chips {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .chip {
    height: 34px;
    padding: 0 16px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text-2);
    font-weight: 600;
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .chip:hover {
    color: var(--text);
    background: var(--hover);
  }
  .chip.on {
    background: transparent;
    border-color: transparent;
    color: var(--accent-ink);
  }
  .chips :global(.tab-ind.pill) {
    background: var(--accent);
  }
  .loading {
    color: var(--text-3);
  }
  .e2e {
    margin: 0;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
</style>
