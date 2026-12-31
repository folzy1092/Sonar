<script lang="ts">
  // Комната: что играет у лидера, участники с ролями, общая очередь с «кто добавил», приглашение друзей и предложения.
  // Кнопки видны всем, но работают по правам роли зрителя (`canControl` и т. д.); каждое нажатие — операция,
  // которую страница отдаёт в `room-live` (предсказание сразу, правда — от сервера).
  import { onMount, tick, untrack } from 'svelte'
  import Cover from '../../components/Cover.svelte'
  import RoomPassword from './RoomPassword.svelte'
  import RoomSpeed from '../../player/RoomSpeed.svelte'
  import Icon from '../../components/Icon.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import { confirm } from '../../lib/confirm.svelte'
  import { tracksText } from '../../lib/format'
  import { player } from '../../player/player.svelte'
  import { account } from '../../lib/account.svelte'
  import { mySubscription } from '../../lib/my-subscription.svelte'
  import { remoteFlags } from '../../lib/remote-flags.svelte'
  import { offline } from '../../lib/offline.svelte'
  import type { RoomTrackDisplay, Track } from '../../lib/api'
  import { roomTrackCard } from '../../lib/rooms/room-display'
  import { anchorPosition, can, canControl, canEditQueue, canManageRoles, mainRole, supportsRoomChoices, type Room, type RoomOp, type RoomRole } from '../../lib/rooms/room-core'
  import { roomContext } from '../../lib/rooms/room-context'
  import { canResync } from '../../lib/rooms/room-playback'
  import { roomLive, type RoomAccess, shareableTrack, type RoomSuggestion } from '../../lib/rooms/room-live.svelte'
  import { windowsRoomText } from '../../lib/rooms/windows-copy'
  import type { Member } from '../../lib/friends-core'

  interface Props {
    room: Room
    viewer: string
    byRef: Map<string, Track>
    displayByRef?: Map<string, RoomTrackDisplay>
    names: Map<string, string>
    title: string
    /** Сколько мест в комнате (решает подписка хоста). */
    capacity: number
    /** Друзья, которых можно позвать (уже сидящих в комнате страница убирает). */
    friends: Member[]
    inviting: string[]
    invited: string[]
    suggestions: RoomSuggestion[]
    /** Часы сервера сейчас: позиция и пауза считаются по ним, а не по часам этого компьютера. */
    serverNow: () => number
    localPaused: boolean
    ontoggle: () => void
    onop: (op: RoomOp) => void
    onleave: () => void
    /** «Синхронизировать»: плеер встаёт на якорь комнаты сейчас. */
    onresync: () => void
    oninvite: (username: string, name: string) => Promise<boolean>
    onsuggestion: (s: RoomSuggestion, toQueue: boolean) => void
  }
  let { room, viewer, byRef, displayByRef = new Map(), names, title, capacity, friends, inviting, invited, suggestions, serverNow, localPaused, ontoggle, onop, onleave, onresync, oninvite, onsuggestion }: Props = $props()

  let now = $state(untrack(() => serverNow()))
  let mounted = false
  onMount(() => {
    mounted = true
    const id = setInterval(() => (now = serverNow()), 500)
    void roomLive.refreshProposals()
    const proposalTimer = setInterval(() => void roomLive.refreshProposals(), 5000)
    return () => { mounted = false; clearInterval(id); clearInterval(proposalTimer) }
  })

  const currentRef = $derived(room.queue[room.pos]?.ref)
  const current = $derived(byRef.get(currentRef ?? ''))
  const currentCard = $derived(currentRef ? card(currentRef) : null)
  const shownDuration = $derived(currentCard?.durationMs ?? 0)
  const shownPosition = $derived(Math.min(shownDuration, anchorPosition(room, now)))
  function card(ref: string) {
    return roomTrackCard(ref, byRef.get(ref), displayByRef.get(ref))
  }
  // Proposal titles reuse already-authorized display data; never request provider metadata for a proposal.
  function proposalTitle(ref: string) {
    const info = card(ref)
    return info.known ? info.title : [info.title, info.artist].filter(Boolean).join(' · ')
  }
  // One observer for the whole queue: only visible rows request metadata, in batches.
  let displayObserver: IntersectionObserver | undefined
  const displayRows = new Map<Element, string>()
  const visibleRows = new Set<Element>()
  function displayVisible(node: HTMLElement, ref: string) {
    if (typeof IntersectionObserver === 'undefined') return
    displayRows.set(node, ref)
    displayObserver ??= new IntersectionObserver(entries => {
      const visible: string[] = []
      for (const e of entries) {
        const source = displayRows.get(e.target)
        if (!source) continue
        if (e.isIntersecting) { visibleRows.add(e.target); visible.push(source) }
        else visibleRows.delete(e.target)
      }
      if (visible.length) roomLive.requestDisplay(visible)
    })
    displayObserver.observe(node)
    return {
      update(next: string) {
        displayRows.set(node, next)
        if (visibleRows.has(node)) roomLive.requestDisplay([next])
      },
      destroy() {
        displayObserver?.unobserve(node)
        displayRows.delete(node)
        visibleRows.delete(node)
        if (!displayRows.size) { displayObserver?.disconnect(); displayObserver = undefined }
      },
    }
  }
  const duration = $derived(current?.duration_ms ?? 0)
  const position = $derived(Math.min(duration, anchorPosition(room, now)))
  const host = $derived(!room.closed && canManageRoles(room, viewer))
  const playing = $derived(room.playing && !localPaused)
  const control = $derived(canControl(room, viewer))
  const resync = $derived(canResync(room, viewer, player.context !== roomContext(room.id)))
  const editQueue = $derived(canEditQueue(room, viewer))
  const manage = $derived(host)
  const choices = $derived(supportsRoomChoices(room))
  const self = $derived(room.members.find(m => m.username === viewer))
  const next = $derived(choices ? room.queue[room.pos + 1] : undefined)
  // Сведение имеет свой серверный протокол, не зависит от полей голосования/готовности очереди.
  const blendNext = $derived(room.queue[room.pos + 1])
  const nextDuration = $derived(blendNext && byRef.get(blendNext.ref)?.duration_ms)
  const plan = $derived(room.blend)
  const blendIssue = $derived.by(() => {
    if (remoteFlags.off('blend')) return t('Сведение временно отключено. Ваша настройка сохранится.')
    if (!mySubscription().deep) return t('Для сведения в комнате нужен Deep у хоста.')
    if (room.speed !== 1) return t('Для сведения выбери скорость 1×.')
    if (!duration || !nextDuration) return t('Загружаю…')
    if (duration - position < 8000 || nextDuration <= 6000) return t('До конца трека слишком мало времени для сведения.')
    if (plan && !room.playing) return t('Продолжи воспроизведение, чтобы подтвердить переход.')
    return ''
  })
  function offerBlend() {
    const a = room.queue[room.pos]?.entry_id
    if (!host || !a || !blendNext?.entry_id || !nextDuration || blendIssue || plan) return
    roomLive.sendBlend(room, { type:'blend.offer', version:1, a, b:blendNext.entry_id, a_end_ms:Math.round(duration),
      b_end_ms:Math.round(nextDuration), b_in_ms:0, duration_ms:6000 })
  }
  const votes = $derived.by(() => {
    const counts = new Map<string, number>()
    for (const { vote_entry: id } of room.members) if (id) counts.set(id, (counts.get(id) ?? 0) + 1)
    return counts
  })

  function answer(ready: boolean) {
    if (next?.entry_id) {
      onop({ type: 'queue.ready', entry_id: next.entry_id, ready: self?.next_ready === ready ? null : ready })
    }
  }
  const nameOf = (u: string) => names.get(u) ?? u

  const ROLE: Record<RoomRole, string> = { host: 'Хост', leader: 'Лидер', dj: 'Диджей', listener: 'Слушатель' }

  const clock = (ms: number) => {
    const s = Math.floor(ms / 1000)
    return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
  }

  // Конец трека у лидера и переход на следующий — в `room-live` (по часам сервера), не здесь.

  const canSetAccess = $derived(host && !room.closed)
  let access = $state<RoomAccess | null>(null)
  let checking = $state(false)
  let removing = $state(false)
  let editing = $state(false)
  let editButton = $state<HTMLButtonElement>()
  let generation = 0

  $effect(() => {
    access = null
    editing = false
    checking = false
    removing = false
    if (canSetAccess) untrack(() => void refreshAccess())
    return () => { generation++ }
  })

  async function refreshAccess(change?: { paused: boolean } | { password: string | null }) {
    if (checking || !host || room.closed || (change && !access)) return
    const request = ++generation
    checking = true
    const patch = change && access ? { version: access.version, ...change } : undefined
    let next = await roomLive.access(room.id, patch)
    // При конфликте получаем актуальную версию. Изменение автоматически не повторяем.
    if (request === generation && patch && !next) next = await roomLive.access(room.id)
    if (request !== generation) return
    access = next
    checking = false
    editing = false
  }

  async function removeMember(username: string) {
    if (!access?.can_remove || removing || !canSetAccess || username === viewer) return
    const request = generation, session = account.sessionGeneration, { id, rev } = room
    const yes = await confirm.ask({
      title: t('Исключить из комнаты'), text: t('Чтобы вернуться, @{name} понадобится новое приглашение', { name: username }),
      yes: t('Исключить из комнаты'), no: t('Отмена'), danger: true,
    })
    if (!yes || !mounted || request !== generation || removing || room.id !== id || !canSetAccess ||
        session !== account.sessionGeneration) return
    removing = true
    try { await roomLive.removeMember(id, username, rev) }
    finally { if (request === generation) removing = false }
  }

  async function removePassword() {
    const request = generation
    const yes = await confirm.ask({
      title: t('Убрать пароль комнаты?'), text: t('Для входа хватит приглашения.'),
      yes: t('Убрать'), no: t('Отмена'), danger: true,
    })
    if (yes && request === generation && access?.password_required) await refreshAccess({ password: null })
  }

  async function cancelPassword() {
    editing = false
    await tick()
    editButton?.focus()
  }

  async function clearQueue() {
    const id = room.id, revision = room.rev, count = room.queue.length
    if (!count || room.host !== viewer) return
    const yes = await confirm.ask({
      title: t('Очистить очередь комнаты?'),
      text: t('Остановить музыку и убрать {count} у всех?', { count: tracksText(count) }),
      yes: t('Очистить'), no: t('Отмена'), danger: true,
    })
    if (yes && mounted && room.id === id && room.rev === revision && !room.closed && room.host === viewer) onop({ type: 'queue.clear' })
  }

  async function closeRoom() {
    const id = room.id
    const yes = await confirm.ask({
      title: t('Закрыть комнату'), yes: t('Закрыть'), no: t('Отмена'), danger: true,
    })
    if (yes && mounted && room.id === id && !room.closed && room.host === viewer) onop({ type: 'close' })
  }

  function addCurrent() {
    const tr = shareableTrack(player.current)
    if (!tr) return
    onop(editQueue ? { type: 'queue.add', ref: tr.ref } : { type: 'suggest', ref: tr.ref })
  }
</script>

  <div class="room">
    <section class="now card">
      <Cover url={currentCard?.cover} size={112} radius="var(--radius-m)" source={currentRef} />
      <div class="meta">
        <small class="kicker">{title}</small>
        <b class="title">{currentCard?.title ?? '—'}</b>
        <span class="artist">{currentCard?.artist ?? ''}</span>
        <div class="progress" aria-hidden="true"><i style:width="{shownDuration ? (shownPosition / shownDuration) * 100 : 0}%"></i></div>
        <div class="row">
          <span class="time">{clock(shownPosition)} / {clock(shownDuration)}</span>
          <span class="controls">
            <button class="round press" disabled={!control} aria-label={t('Предыдущий трек')} onclick={() => onop({ type: 'prev' })}><Icon name="prev" size={18} /></button>
            <button
              class="round big press"
              disabled={!room.queue.length || (!host && !room.playing && !localPaused)}
              aria-label={localPaused ? t('Вернуться в эфир') : playing ? t('Пауза') : t('Играть')}
              onclick={ontoggle}
            >
              <Icon name={playing ? 'pause' : 'play'} size={20} filled />
            </button>
            <button class="round press" disabled={!control} aria-label={t('Следующий трек')} onclick={() => onop({ type: 'next' })}><Icon name="next" size={18} /></button>
          </span>
        </div>
        <small class="hint">
          {#if host}
            {t('Пульт у тебя: пауза и перемотка — у всех сразу')}
          {:else if localPaused}
            {t('Пауза у тебя')}
          {:else if !room.playing}
            {t('Хост поставил на паузу')}
          {:else}
            {control ? t('Ты выбираешь треки и перематываешь для всех. Пауза только у тебя.') : t('Пауза действует только у тебя.')}
          {/if}
        </small>
        <RoomSpeed {room} {viewer} {onop} />
        {#if localPaused}
          <button class="pill press sync" onclick={ontoggle}>{t('Вернуться в эфир')}</button>
        {:else if resync}
          <!-- слушатель уехал от лидера (пауза, звонок, плохая сеть) — встать на его позицию сейчас, не ждать подстройки -->
          <button class="pill press sync" onclick={onresync}>{t('Синхронизировать')}</button>
        {/if}
      </div>
    </section>

    <section class="members card">
      <h3>{t('Участники')} <span class="count">{room.members.length} / {capacity}</span></h3>
      {#if next?.entry_id}
        <div class="tt">
          <small>{t('Следующий трек')}</small>
          <b>{card(next.ref).title}</b>
          <small>{card(next.ref).artist}</small>
        </div>
        <div class="answers">
          <button class="pill press" aria-pressed={self?.next_ready === true} class:on={self?.next_ready === true} onclick={() => answer(true)}>{t('Готов слушать')}</button>
          <button class="pill press" aria-pressed={self?.next_ready === false} class:on={self?.next_ready === false} onclick={() => answer(false)}>{t('Не могу слушать')}</button>
        </div>
        <p class="note">{t('Твой ответ видят участники. Если кто-то не может слушать, остальные продолжают.')}</p>
      {/if}
      {#if roomLive.blendProtocol && !room.closed && self && (host || plan) && (blendNext?.entry_id || plan)}
          <div class="room-mix" role="group" aria-label={t('Сведение')}>
            {#if plan}
              <p class="note" role="status">
                {#if plan.stage === 'armed'}
                  {t('Переход согласован · {s} с', {s: plan.duration_ms / 1000})}
                {:else if plan.stage === 'unavailable'}
                  {t('Не все устройства могут воспроизвести переход. Треки пойдут по очереди.')}
                {:else}
                  {t('Готовы к сведению · {n} из {total}', {n:plan.ready.length, total:room.members.length})}
                {/if}
              </p>
            {/if}
            {#if host}
              {#if (!plan || plan.stage === 'preparing') && blendIssue}
                <p class="note">{blendIssue}</p>
              {/if}
              <div class="answers">
                {#if !plan}
                  <button class="pill press" disabled={!!blendIssue} onclick={offerBlend}>{t('Подготовить сведение на 6 с')}</button>
                {:else}
                  {@const id = plan.id}
                  {#if plan.stage === 'preparing'}
                    <button class="pill press" disabled={!!blendIssue || !room.members.every(m => plan?.ready.includes(m.username))}
                      onclick={() => roomLive.sendBlend(room, {type:'blend.start', id})}>{t('Свести треки')}</button>
                  {/if}
                  <button class="pill press" onclick={() => roomLive.sendBlend(room, {type:'blend.cancel', id})}>{t('Без сведения')}</button>
                {/if}
              </div>
            {/if}
          </div>
      {/if}
      <ul use:cascade>
        {#each room.members as m (m.username)}
          {@const role = mainRole(room, m.username)}
          {@const canPass = !room.closed && m.username !== room.leader && can(room, viewer, 'leader.set', m.username)}
          <li class:me={m.username === viewer} title={m.username === viewer ? t('это ты') : undefined}>
            <span class="ava">
              {#if m.avatar_url}<img src={offline.src(m.avatar_url)} alt="" />{:else}{nameOf(m.username).slice(0, 1).toUpperCase()}{/if}
            </span>
            <span class="who">
              <b>{nameOf(m.username)}</b>
              <small class="role role-{role}">
                {#if room.leader === m.username}<Icon name="crown" size={12} />{/if}
                {role ? t(ROLE[role]) : ''}{#if room.host === m.username && room.leader !== m.username} · {t('пульт отдан')}{/if}
              </small>
              {#if m.queue_editor && role === 'listener'}
                <small class="role">{t('Правка очереди')}</small>
              {/if}
              {#if next?.entry_id && m.next_ready != null}
                <small class="role role-ready">{m.next_ready ? t('Готов слушать') : t('Не могу слушать')}</small>
              {/if}
            </span>
            {#if canPass || (manage && m.username !== room.host)}
              <span class="mact">
                {#if canPass}
                  <button class="pill press" onclick={() => onop({ type: 'leader.set', username: m.username })}>
                    {t(m.username === room.host ? (host ? 'Забрать пульт' : 'Вернуть пульт хосту') : 'Отдать пульт')}
                  </button>
                {/if}
                {#if manage && m.username !== room.host}
                  <button class="pill press" aria-pressed={room.djs.includes(m.username)} class:on={room.djs.includes(m.username)} onclick={() => onop({ type: 'dj.set', username: m.username, on: !room.djs.includes(m.username) })}>
                    {t('Диджей')}
                  </button>
                  {#if choices && (role === 'listener' || m.queue_editor)}
                    <button class="pill press" aria-pressed={m.queue_editor} class:on={m.queue_editor}
                      aria-label={t('Правка очереди для {name}', { name: nameOf(m.username) })}
                      onclick={() => onop({ type: 'queue.editor.set', username: m.username, on: !m.queue_editor })}>
                      {t('Правка очереди')}
                    </button>
                  {/if}
                  {#if canSetAccess && access?.can_remove}
                    <button class="pill press" disabled={removing} onclick={() => removeMember(m.username)}>
                      {t('Исключить из комнаты')}
                    </button>
                  {/if}
                {/if}
              </span>
            {/if}
          </li>
        {/each}
      </ul>
      <p class="note">{t('Эквалайзер и эффекты остаются на твоём устройстве.')}</p>
      {#if viewer === room.host}
        <div class="access" role="group" aria-label={t('Вход в комнату')} aria-busy={checking}>
          {#if access}
            <p class="note" role="status">
              {access.paused ? t('Вход приостановлен') : t('Вход по приглашению')}
              · {access.password_required ? t('С паролем') : t('Без пароля')}
            </p>
            {#if editing}
              <RoomPassword label={t('Новый пароль')} busy={checking}
                send={(password) => refreshAccess({ password })} cancel={cancelPassword}>
                {#snippet actions(blocked)}
                  <button class="pill press on" disabled={blocked}>{t('Сохранить')}</button>
                  <button type="button" class="pill press" disabled={checking} onclick={cancelPassword}>{t('Отмена')}</button>
                {/snippet}
              </RoomPassword>
            {:else}
              <button class="pill press" disabled={checking} onclick={() => refreshAccess({ paused: !access!.paused })}>
                {access.paused ? t('Возобновить вход') : t('Приостановить вход')}
              </button>
              <button class="pill press" bind:this={editButton} disabled={checking} onclick={() => editing = true}>
                {access.password_required ? t('Сменить пароль') : t('Установить пароль')}
              </button>
              {#if access.password_required}
                <button class="pill press" disabled={checking} onclick={removePassword}>{t('Убрать пароль')}</button>
              {/if}
            {/if}
          {:else if checking}
            <p class="note">{t('Загружаю…')}</p>
          {:else}
            <p class="note" role="status">{t('Настройки входа недоступны')}</p>
            <button class="pill press" onclick={() => refreshAccess()}>{t('Повторить')}</button>
          {/if}
        </div>
        <button class="danger press" onclick={closeRoom}><Icon name="x" size={14} />{t('Закрыть комнату')}</button>
      {:else}
        <button class="danger press" onclick={onleave}><Icon name="x" size={14} />{t('Выйти из комнаты')}</button>
      {/if}
    </section>

    <section class="invite card">
      <h3>{t('Позвать друга')}</h3>
      {#if room.members.length >= capacity}
        <p class="note">{t('В комнате нет мест')}</p>
      {:else if friends.length}
        <ul>
          {#each friends as f (f.username)}
            {@const name = f.display_name || f.username}
            {@const sending = inviting.includes(f.username)}
            {@const sent = invited.includes(f.username)}
            <li>
              <span class="ava">
                {#if f.avatar_url}<img src={offline.src(f.avatar_url)} alt="" />{:else}{name.slice(0, 1).toUpperCase()}{/if}
              </span>
              <span class="who"><b title={name}>{name}</b></span>
              {#if sent}
                <span class="sent" role="status" aria-label={t('{name} позван в комнату', { name })}>
                  <Icon name="check" size={14} />{windowsRoomText('Приглашение отправлено')}
                </span>
              {:else}
                <button class="pill press" disabled={sending} aria-busy={sending}
                  aria-label={`${sending ? t('Отправляю…') : t('Позвать')} · ${name}`}
                  onclick={() => oninvite(f.username, name)}>
                  {sending ? t('Отправляю…') : t('Позвать')}
                </button>
              {/if}
            </li>
          {/each}
        </ul>
      {:else}
        <p class="note">{t('Позвать некого: все друзья уже здесь или список пуст')}</p>
      {/if}
    </section>

    <section class="queue card">
      <div class="qhead">
        <h3>{t('Очередь комнаты')}</h3>
        {#if viewer === room.host && room.queue.length}
          <button class="pill press" onclick={clearQueue}>{t('Очистить очередь')}</button>
        {/if}
        <button class="pill press" disabled={!shareableTrack(player.current)} onclick={addCurrent}>
          <Icon name="plus" size={14} />{editQueue ? t('Добавить, что играет у меня') : t('Предложить, что играет у меня')}
        </button>
      </div>
      {#if roomLive.batchProtocol && roomLive.personalBatch?.refs.length}
        <button class="pill press" disabled={roomLive.batchBusy || roomLive.batchRetry} onclick={() => roomLive.submitPersonalBatch()}>
          <Icon name="queue" size={14} />{editQueue ? t('Добавить мою очередь') : t('Предложить мою очередь')} · {tracksText(roomLive.personalBatch.refs.length)}
        </button>
      {/if}
      {#if roomLive.batchRetry}
        <button class="pill press" disabled={roomLive.batchBusy} onclick={() => roomLive.retryBatch()}>{t('Повторить отправку очереди')}</button>
      {/if}
      {#if host && roomLive.proposals.length}
        <ul class="suggest">
          {#each roomLive.proposals as proposal (proposal.id)}
            <li>
              <span class="tt">
                <b>{t('{name} предлагает', { name: nameOf(proposal.by) })} · {tracksText(proposal.count)}</b>
                <small>{proposal.refs.slice(0, 3).map(ref => proposalTitle(ref)).join(' · ')}</small>
                <details>
                  <summary>{t('Вся очередь')}</summary>
                  <ol class="proposal-refs">{#each proposal.refs as ref, index (index)}<li>{proposalTitle(ref)}</li>{/each}</ol>
                </details>
              </span>
              <button class="pill press" disabled={roomLive.batchBusy} onclick={() => roomLive.resolveBatch(proposal, true)}>{t('В очередь')}</button>
              <button class="icon press" disabled={roomLive.batchBusy} aria-label={t('Не надо')} title={t('Не надо')} onclick={() => roomLive.resolveBatch(proposal, false)}><Icon name="x" size={14} /></button>
            </li>
          {/each}
        </ul>
      {/if}
      {#if suggestions.length}
        <ul class="suggest">
          {#each suggestions as s (s.by + s.ref)}
            {@const info = card(s.ref)}
            <li use:displayVisible={s.ref}>
              <span class="tt">
                <b>{info.title}</b>
                <small>{t('{name} предлагает', { name: nameOf(s.by) })}{info.artist ? ` · ${info.artist}` : ''}</small>
              </span>
              {#if editQueue}
                <button class="pill press" onclick={() => onsuggestion(s, true)}>{t('В очередь')}</button>
              {/if}
              <button class="icon press" aria-label={t('Не надо')} title={t('Не надо')} onclick={() => onsuggestion(s, false)}><Icon name="x" size={14} /></button>
            </li>
          {/each}
        </ul>
      {/if}
      <ol use:cascade>
        {#each room.queue as item, i (item.entry_id ?? item.ref + ':' + i)}
          {@const info = card(item.ref)}
          {@const entry = item.entry_id}
          <li use:displayVisible={item.ref} class:playing={i === room.pos} class:past={i < room.pos}>
            <button class="pick" disabled={!control || i === room.pos} onclick={() => onop({ type: 'jump', index: i })}>
              <span class="n">{#if i === room.pos}<Icon name="waveform" size={14} />{:else}{i + 1}{/if}</span>
              <Cover url={info.cover} size={36} source={item.ref} />
              <span class="tt">
                <b>{info.title}</b>
                <small>{info.artist}</small>
              </span>
            </button>
            <small class="by" title={t('Кто добавил')}><Icon name="user" size={12} />{item.added_by === viewer ? t('Ты') : nameOf(item.added_by)}</small>
            {#if choices && i > room.pos && entry}
              {@const count = votes.get(entry) ?? 0}
              {@const voted = self?.vote_entry === entry}
              {@const label = t('Голос за следующий трек «{track}». Всего голосов {count}', { track: info.known ? info.title : String(i + 1), count })}
              <button class="pill press" aria-pressed={voted} class:on={voted} title={label} aria-label={label}
                onclick={() => onop({ type: 'queue.vote', entry_id: entry, on: !voted })}>
                <Icon name="like" size={14} filled={voted} />{count}
              </button>
              {#if editQueue && count > 0 && i > room.pos + 1}
                <button class="pill press" onclick={() => onop({ type: 'queue.move', from: i, to: room.pos + 1 })}>{t('Поставить следующим')}</button>
              {/if}
            {/if}
            {#if editQueue && i !== room.pos}
              <button class="icon press" aria-label={t('Убрать')} title={t('Убрать')} onclick={() => onop({ type: 'queue.remove', index: i })}><Icon name="x" size={14} /></button>
            {/if}
          </li>
        {/each}
      </ol>
    </section>
  </div>

<style>
  .room {
    container-type: inline-size;
    min-width: 0;
    display: grid;
    grid-template-columns: minmax(0, 1.4fr) minmax(260px, 1fr);
    grid-template-areas: 'now members' 'queue members' 'queue invite';
    align-items: start;
    gap: 16px;
  }
  @media (max-width: 860px) {
    .room {
      grid-template-columns: minmax(0, 1fr);
      grid-template-areas: 'now' 'members' 'invite' 'queue';
    }
  }
  .card {
    min-width: 0;
    padding: 16px;
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
  }
  .now {
    grid-area: now;
    display: flex;
    gap: 16px;
    align-items: center;
  }
  .members {
    grid-area: members;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .queue {
    grid-area: queue;
  }
  .invite {
    grid-area: invite;
  }
  .sent {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    min-height: 28px;
    max-width: 60%;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
    overflow-wrap: anywhere;
  }
  .sent :global(svg) { flex: none; color: var(--accent); }
  .proposal-refs { max-height: 12rem; overflow-y: auto; margin: .4rem 0; padding-left: 1.4rem; }
  .suggest .proposal-refs li { display: list-item; padding: 2px 0; }
  .invite ul,
  .suggest {
    list-style: none;
    margin: 0 0 10px;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 6px;
  }
  .invite li,
  .suggest li {
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .suggest li {
    padding: 6px 8px;
    border-radius: var(--radius-m);
    background: var(--hover);
  }
  .suggest .tt {
    flex: 1;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    flex: 1;
  }
  .kicker,
  .hint,
  .time,
  .note {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .title {
    font-size: calc(18px * var(--fs, 1));
    font-weight: 700;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .artist {
    color: var(--text-2);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .progress {
    height: 4px;
    margin: 10px 0 6px;
    border-radius: 2px;
    background: var(--track);
    overflow: hidden;
  }
  .progress i {
    display: block;
    height: 100%;
    background: var(--accent);
    transition: width 0.5s linear;
  }
  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }
  .sync {
    align-self: flex-start;
    margin-top: 6px;
  }
  .controls {
    display: flex;
    align-items: center;
    gap: 6px;
  }
  .round {
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    border-radius: 50%;
    color: var(--text);
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease);
  }
  .round:hover:not(:disabled) {
    background: var(--hover);
  }
  .round.big {
    width: 40px;
    height: 40px;
    background: var(--accent);
    color: var(--accent-ink);
  }
  .round:disabled {
    opacity: 0.4;
    cursor: default;
  }
  h3 {
    margin: 0;
    font-size: calc(15px * var(--fs, 1));
    font-weight: 700;
  }
  .count {
    color: var(--text-3);
    font-weight: 600;
    margin-left: 4px;
  }
  ul,
  ol {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .members li {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    padding: 6px 8px;
    margin: 0 -8px;
    border-radius: var(--radius-m);
    transition: background var(--fast) var(--ease);
  }
  .members li.me {
    background: var(--accent-soft);
  }
  .ava {
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    flex-shrink: 0;
    border-radius: 50%;
    overflow: hidden;
    background: var(--surface-3);
    color: var(--text-2);
    font-weight: 700;
  }
  .ava img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .who {
    display: flex;
    flex-direction: column;
    min-width: 0;
    flex: 1 1 8em;
  }
  .who b {
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .role {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .role-ready,
  .role-leader,
  .role-host {
    color: var(--text-2);
  }
  .answers,
  .mact {
    display: flex;
    max-width: 100%;
    flex-wrap: wrap;
    gap: 6px;
  }
  .access {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .access .note { width: 100%; }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-height: 28px;
    max-width: 100%;
    overflow-wrap: anywhere;
    white-space: normal;
    padding: 4px 10px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .pill:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .pill.on {
    background: var(--accent-soft);
    border-color: transparent;
    color: var(--text);
  }
  .pill:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .danger {
    display: inline-flex;
    align-items: center;
    align-self: flex-start;
    gap: 6px;
    height: 32px;
    padding: 0 12px;
    border-radius: 10px;
    color: var(--danger);
    font-weight: 600;
    font-size: calc(13px * var(--fs, 1));
  }
  .danger:hover {
    background: color-mix(in srgb, var(--danger) 12%, transparent);
  }
  .qhead {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 10px;
  }
  .queue li {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    border-radius: var(--radius-m);
    padding-right: 6px;
    transition: background var(--fast) var(--ease);
  }
  .queue li:hover {
    background: var(--hover);
  }
  .queue li.playing {
    background: var(--accent-soft);
  }
  .queue li.past {
    opacity: 0.55;
  }
  .pick {
    display: flex;
    align-items: center;
    gap: 10px;
    flex: 1 1 12em;
    min-width: 0;
    padding: 6px 8px;
    text-align: left;
    color: inherit;
  }
  .pick:disabled {
    cursor: default;
  }
  .n {
    width: 20px;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
    text-align: center;
    flex-shrink: 0;
  }
  .tt {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .tt b,
  .tt small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .tt b {
    font-weight: 600;
  }
  .tt small,
  .by {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .by {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    max-width: 100%;
    overflow-wrap: anywhere;
  }
  .icon {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: 50%;
    color: var(--text-3);
  }
  .icon:hover {
    background: var(--hover);
    color: var(--text);
  }
  .primary {
    height: 36px;
    padding: 0 16px;
    border-radius: 10px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 600;
  }
  @container (width < 490px) {
    .now { flex-direction: column; align-items: stretch; }
    .row { flex-wrap: wrap; }
    .qhead h3 { width: 100%; }
    .who { min-width: 7em; }
  }
</style>
