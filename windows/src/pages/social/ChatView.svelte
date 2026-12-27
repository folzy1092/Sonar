<script lang="ts">
  // Личные и групповые чаты. Быстрое приглашение в комнату доступно только в личном диалоге.
  import { messageMoments, momentBody, momentLink, momentTime, type TrackMoment } from '../../lib/dm/moment'
  import { openMoment } from '../../lib/track-link-live'
  import { account } from '../../lib/account.svelte'
  import { clientId } from '../../lib/dm/dm-live.svelte'
  import { chatDrafts } from '../../lib/dm/dm-drafts.svelte'
  import { tick, untrack, onMount } from 'svelte'
  import Cover from '../../components/Cover.svelte'
  import Icon from '../../components/Icon.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import { player } from '../../player/player.svelte'
  import { toast } from '../../lib/toast.svelte'
  import { router } from '../../app/router.svelte'
  import { trackMenu } from '../../lib/menu.svelte'
  import { attachmentAction } from '../../lib/attachment-action'
  import { windowsRoomText } from '../../lib/rooms/windows-copy'
  import { roomLabel, roomLive } from '../../lib/rooms/room-live.svelte'
  import type { RoomSeed } from '../../lib/rooms/room-seed'
  import RoomStart from './RoomStart.svelte'
  import type { ListTrack, Track } from '../../lib/api'
  import {
    canDelete, canEdit, checkDraft, deleteMessage, editMessage, groupRuns, parseSonarLinks, replyPreview, seenByPeer, timeline,
    unreadCount, type DMAttachment, type DMMessage,
  } from '../../lib/dm/dm-core'
  import type { DemoChat } from './social-demo'

  interface Props {
    chat: DemoChat
    me: string
    names: Map<string, string>
    byRef: Map<string, ListTrack>
    /** `false` (или промис с ним) — не ушло: текст возвращается в поле ввода. */
    onsend: (m: DMMessage) => void | boolean | Promise<boolean | void>
    onreplace: (m: DMMessage) => void
    onread: (threadId: string) => void
    hasOlder?: (threadId: string) => boolean
    onolder?: (threadId: string) => Promise<void>
    onopenroom: () => void
    /** Открытый тред; снаружи — чтобы «Написать» в профиле открывал нужный чат и опрос не сбрасывал выбор. */
    active?: string
    /** Групповые чаты (COMMUNITY Э4): своё название треда (иначе — собеседник). */
    titleOf?: (threadId: string) => string | null
    /** Почему писать нельзя (мут) — текст вместо поля ввода; null — можно. */
    lockOf?: (threadId: string) => string | null
    /** Непрочитанные треда снаружи (у групп ленту тянем только открытого чата — счёт даёт сервер). */
    unreadOf?: (threadId: string) => number
  }
  let {
    chat, me, names, byRef, onsend, onreplace, onread, hasOlder, onolder, onopenroom, titleOf, lockOf, unreadOf,
    active = $bindable(untrack(() => chat.threads[0]?.id ?? '')),
  }: Props = $props()
  const composer = $derived(chatDrafts.forThread(me, account.sessionGeneration, active))
  onMount(() => {
    if (composer.text || composer.attached.length || composer.replyTo) field?.focus({ preventScroll: true })
  })
  let feed: HTMLElement | undefined = $state()
  let loadingOlder = $state(false)
  let field: HTMLTextAreaElement | undefined = $state()

  const thread = $derived(chat.threads.find((th) => th.id === active))
  const line = $derived(timeline(chat.messages, active))
  const runs = $derived(groupRuns(line))
  const byId = $derived(new Map(chat.messages.map((m) => [m.id, m])))
  const nameOf = (u: string) => (u === me ? t('Ты') : (names.get(u) ?? u))
  const threadTitle = (th: DemoChat['threads'][number]) => titleOf?.(th.id) ?? (th.room_id ? t('Чат комнаты') : nameOf(th.peer ?? ''))
  /** Групповой чат — у него свой значок, а не первая буква собеседника. */
  const isGroup = (th: DemoChat['threads'][number]) => !!titleOf?.(th.id)
  const lock = $derived(lockOf?.(active) ?? null)
  const lastOf = (id: string) => timeline(chat.messages, id).at(-1)
  const timeOf = (ms: number) => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })

  const peer = $derived(thread && !thread.room_id && !isGroup(thread) && !lock ? thread.peer : null)
  const room = $derived(roomLive.room?.closed ? null : roomLive.room)
  const incoming = $derived(peer && roomLive.invites.find(i => i.from === peer))
  const invited = $derived(!!room && !!peer && roomLive.invited.includes(peer))
  const together = $derived(!!peer && room?.members.some(m => m.username === peer))
  const disabled = $derived(!roomLive.usable || roomLive.me !== me || roomLive.busy || (!!peer && roomLive.inviting.includes(peer)))
  let confirm = $state.raw<{ thread: string; peer: string; me: string; roomId?: string } | null>(null)
  let opener = $state<HTMLButtonElement>()
  let submitInvite = $state<HTMLButtonElement>()

  $effect(() => {
    if (confirm && (confirm.thread !== active || confirm.me !== me || confirm.peer !== peer ||
        !roomLive.usable || room?.id !== confirm.roomId || incoming || together || invited)) confirm = null
  })

  function closeInvite() {
    confirm = null
    void tick().then(() => opener?.focus({ preventScroll: true }))
  }

  export function rememberPosition() {
    composer.returnScroll = feed?.scrollTop ?? null
  }

  function roomAction() {
    if (disabled || !peer) return
    if (together || invited) return onopenroom()
    if (incoming) {
      if (roomLive.openFromChat(incoming.room_id, peer)) onopenroom()
      return
    }
    if (confirm) return closeInvite()
    confirm = { thread: active, peer, me, roomId: room?.id }
    void tick().then(() => submitInvite?.focus({ preventScroll: true }))
  }

  async function sendInvitation(seed?: RoomSeed) {
    const req = confirm
    if (!req || disabled || req.thread !== active || req.peer !== peer || req.me !== me || req.roomId !== room?.id) return
    const sent = await roomLive.inviteFromChat(req.thread, req.peer, nameOf(req.peer), seed, onsend)
    if (active !== req.thread || me !== req.me || document.activeElement !== document.body) return
    if (sent && !confirm) opener?.focus({ preventScroll: true })
    else if (confirm === req) submitInvite?.focus({ preventScroll: true })
  }

  function escapeInvite(e: KeyboardEvent) {
    if (!confirm || roomLive.busy || e.key !== 'Escape') return
    e.preventDefault()
    e.stopImmediatePropagation()
    closeInvite()
  }

  // открыли чат — всё прочитано, лента — к последнему сообщению
  $effect(() => {
    const id = active
    if (id) untrack(() => onread(id))
  })
  // пришло новое от собеседника в открытый чат — тоже прочитано (у друга появится «прочитано»)
  $effect(() => {
    const last = line.at(-1)
    if (!last || last.from === me) return
    untrack(() => {
      if (thread && last.sent_at > thread.my_read_at) onread(active)
    })
  })
  $effect(() => {
    active
    line.at(-1)?.id
    const box = feed
    const draft = composer
    void tick().then(() => {
      if (!box || box !== feed || draft !== composer) return
      box.scrollTop = draft.returnScroll ?? box.scrollHeight
      draft.returnScroll = null
    })
  })

  async function loadOlder() {
    const box = feed
    const id = active
    if (!box || !onolder || loadingOlder) return
    const height = box.scrollHeight
    const top = box.scrollTop
    loadingOlder = true
    try {
      await onolder(id)
      await tick()
      if (active === id && feed === box) box.scrollTop = top + box.scrollHeight - height
    } finally {
      loadingOlder = false
    }
  }

  const trackAttachment = (tr: { ref: string; title: string; artist: string; cover_url: string | null }): DMAttachment => ({
    kind: 'track', ref: tr.ref, title: tr.title, artist: tr.artist, cover_url: tr.cover_url,
  })

  const shareMoment = $derived(player.canShareMoment && player.current ? momentLink({
    ref: player.current.ref, at: Math.floor(player.positionMs), duration: Math.round(player.durationMs),
  }) : null)

  function appendMoment() {
    const link = shareMoment
    if (!link || composer.editing) return
    if (!composer.text.split(/\s+/).includes(link)) composer.text += (composer.text ? '\n' : '') + link + ' '
    field?.focus()
  }

  let opening = 0
  let pendingMoment = $state(false)
  $effect(() => {
    void composer
    pendingMoment = false
    return () => { opening++ }
  })
  async function listenAt(moment: TrackMoment) {
    const request = ++opening
    const draft = composer
    pendingMoment = true
    try {
      await openMoment(moment, () => request === opening && draft === composer)
    } finally {
      if (request === opening) pendingMoment = false
    }
  }

  function attachCurrent() {
    const tr = player.current
    if (!tr || composer.attached.some((a) => a.kind === 'track' && a.ref === tr.ref)) return
    composer.attached = [...composer.attached, trackAttachment(tr)]
  }

  function submit() {
    if (composer.editing) {
      const msg = byId.get(composer.editing)
      const next = msg && editMessage(msg, me, composer.text, Date.now())
      if (!next) return
      onreplace(next)
      composer.editing = null
      composer.text = ''
      return
    }
    // ссылки на треки из медиатеки — карточками
    const fromLinks = parseSonarLinks(composer.text)
      .filter((l) => l.kind === 'track' && byRef.has(l.value) && !composer.attached.some((a) => a.kind === 'track' && a.ref === l.value))
      .map((l) => trackAttachment(byRef.get(l.value)!))
    const all = [...composer.attached, ...fromLinks]
    const ok = checkDraft(composer.text, all)
    if (!ok.ok) {
      if (ok.error !== 'empty') toast.show(ok.error === 'too_long' ? t('Слишком длинное сообщение') : t('Не больше четырёх вложений'))
      return
    }
    const submission = composer.submission(ok.text, all, clientId)
    const result = onsend({
      id: submission.id,
      thread_id: active,
      from: me,
      text: ok.text,
      attachments: all,
      reply_to: composer.replyTo,
      sent_at: Date.now(),
      edited_at: null,
      deleted: false,
    })
    const restore = composer.sending(submission)
    void Promise.resolve(result).then(ok => { if (ok === false) restore() }, restore)
  }

  function onkey(e: KeyboardEvent) {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      submit()
    } else if (e.key === 'Escape') cancel()
  }

  function startEdit(m: DMMessage) {
    composer.editing = m.id
    composer.replyTo = null
    composer.text = m.text
    void tick().then(() => field?.focus())
  }

  function startReply(m: DMMessage) {
    composer.replyTo = m.id
    composer.editing = null
    void tick().then(() => field?.focus())
  }

  function cancel() {
    if (composer.editing) composer.text = ''
    composer.editing = null
    composer.replyTo = null
  }

  function remove(m: DMMessage) {
    const next = deleteMessage(m, me)
    if (next) onreplace(next)
  }

  /** Трек из карточки: из медиатеки, а нет его там — по данным карточки (сыграет сервис или резерв из другого). */
  function trackOf(ref: string): ListTrack | Track | null {
    const own = byRef.get(ref)
    if (own) return own
    for (const m of chat.messages)
      for (const a of m.attachments)
        if (a.kind === 'track' && a.ref === ref)
          return { ref, title: a.title, artist: a.artist, artists: [], album: null, duration_ms: 0, cover_url: a.cover_url, url: null, explicit: false, available: true }
    return null
  }

  function playTrack(ref: string) {
    const tr = trackOf(ref)
    if (tr) void player.playList([tr], 0, null, t('Из сообщений'))
    else toast.show(t('Трек не найден'))
  }

  /** Клик по карточке-вложению: что делать — решает `attachmentAction`. */
  function runAttachment(a: DMAttachment) {
    const act = attachmentAction(a)
    if (act.do === 'play-track') playTrack(act.ref)
    else if (act.do === 'open-shared') router.go('shared', act.code)
  }

  function attKey(e: KeyboardEvent, a: DMAttachment) {
    if (e.target !== e.currentTarget || (e.key !== 'Enter' && e.key !== ' ')) return
    e.preventDefault()
    runAttachment(a)
  }

  /** Правый клик по карточке трека — то же меню трека, что в строках. */
  function openTrackMenu(e: MouseEvent, ref: string) {
    e.preventDefault()
    const tr = trackOf(ref)
    if (tr) trackMenu.open({ track: tr }, e.clientX, e.clientY, e.currentTarget instanceof HTMLElement ? e.currentTarget : null)
  }

  function queueTrack(ref: string) {
    const tr = trackOf(ref)
    if (!tr) return toast.show(t('Трек не найден'))
    void player.addToQueue([tr], false)
    toast.show(t('Добавлено в очередь'))
  }
</script>

<svelte:window onkeydowncapture={escapeInvite} />

<div class="chat">
  <aside class="threads card">
    <ul use:cascade>
      {#each chat.threads as th (th.id)}
        {@const last = lastOf(th.id)}
        {@const unread = unreadOf ? unreadOf(th.id) : unreadCount(th, chat.messages, me)}
        <li>
          <button class="th" class:on={active === th.id} onclick={() => (active = th.id)}>
            <span class="ava" class:grp={isGroup(th)}>{#if th.room_id || isGroup(th)}<Icon name={isGroup(th) ? 'world' : 'group'} size={16} />{:else}{threadTitle(th).slice(0, 1).toUpperCase()}{/if}</span>
            <span class="tt">
              <b>{threadTitle(th)}</b>
              <small>{last ? (replyPreview(last, 40) ?? t('Сообщение удалено')) : ''}</small>
            </span>
            {#if unread && active !== th.id}<span class="dot">{unread}</span>{/if}
          </button>
        </li>
      {/each}
    </ul>
  </aside>

  <section class="feed card">
    {#if peer}
      <header class="room-head">
        <span class="tt">
          <b>{nameOf(peer)}</b>
          {#if together}<small>{t('{name} уже в комнате', { name: nameOf(peer) })}</small>
          {:else if invited}<small role="status">{windowsRoomText('Приглашение отправлено')}</small>
          {:else if incoming}<small>{t('Приглашение в комнату')}</small>{/if}
        </span>
        <button class="listen press" class:on={!!incoming || !!confirm} bind:this={opener}
          aria-expanded={together || invited || incoming ? undefined : !!confirm}
          {disabled} onclick={roomAction}>
          <Icon name="headphones" size={17} />
          {together || invited ? windowsRoomText('Открыть комнату') : incoming ? t('Войти') : room ? t('Пригласить') : windowsRoomText('Слушать вместе')}
        </button>
      </header>
      {#if confirm && room}
        <div class="room-confirm" role="group" aria-label={t('Приглашение в комнату')}>
          <span class="ava"><Icon name="headphones" size={18} /></span>
          <span class="tt">
            <small>{t('Приглашение в комнату')}</small>
            <b>{roomLabel(room)}</b>
          </span>
          <button class="join press" bind:this={submitInvite} {disabled} onclick={() => sendInvitation()}>
            {disabled ? t('Загружаю…') : t('Пригласить')}
          </button>
          <button class="mini" aria-label={t('Закрыть')} onclick={closeInvite}><Icon name="x" size={16} /></button>
        </div>
      {:else if confirm}
        <RoomStart busy={disabled} send={sendInvitation} cancel={closeInvite}>
          {#snippet actions(submit, blocked)}
            <button class="listen press" {disabled} onclick={closeInvite}>{t('Отмена')}</button>
            <button class="join press" bind:this={submitInvite} disabled={blocked} onclick={submit}>
              {disabled ? t('Загружаю…') : windowsRoomText('Создать и пригласить')}
            </button>
          {/snippet}
        </RoomStart>
      {/if}
    {/if}
    <div class="scroll" bind:this={feed} style:overflow-anchor="none">
      {#if hasOlder?.(active)}
        <button type="button" disabled={loadingOlder} onclick={loadOlder}>{t('Загрузить предыдущие сообщения')}</button>
      {/if}
      {#each runs as run (run[0].id)}
        {@const mine = run[0].from === me}
        <div class="run" class:mine>
          <small class="author">{nameOf(run[0].from)}</small>
          {#each run as m (m.id)}
            {@const quote = m.reply_to ? byId.get(m.reply_to) : undefined}
            <div class="msg" class:deleted={m.deleted}>
              {#if m.reply_to}
                <div class="quote"><Icon name="reply" size={12} />{replyPreview(quote, 60) ?? t('Сообщение удалено')}</div>
              {/if}
              {#if m.deleted}
                <i>{t('Сообщение удалено')}</i>
              {:else}
                {@const moments = messageMoments(m.text)}
                {@const body = momentBody(m.text, moments)}
                {#if body}<p>{body}</p>{/if}
                {#each moments as moment}
                  <button class="join press" disabled={pendingMoment} onclick={() => listenAt(moment)}>
                    {t('Слушать с {time}', { time: momentTime(moment.at) })}
                  </button>
                {/each}
                {#each m.attachments as a, i (i)}
                  <!-- вся карточка нажимается (attachment-action.ts): трек играет, правый клик — меню трека, плейлист и комната открываются -->
                  {#if a.kind === 'track'}
                    <div
                      class="att link"
                      role="button"
                      tabindex="0"
                      onclick={() => runAttachment(a)}
                      onkeydown={(e) => attKey(e, a)}
                      oncontextmenu={(e) => openTrackMenu(e, a.ref)}
                    >
                      <Cover url={a.cover_url} size={44} source={a.ref} />
                      <span class="tt"><b>{a.title}</b><small>{a.artist}</small></span>
                      <button class="mini press" aria-label={t('Играть')} title={t('Играть')} onclick={(e) => (e.stopPropagation(), playTrack(a.ref))}><Icon name="play" size={14} filled /></button>
                      <button class="mini press" aria-label={t('В очередь')} title={t('В очередь')} onclick={(e) => (e.stopPropagation(), queueTrack(a.ref))}><Icon name="queue" size={14} /></button>
                    </div>
                  {:else if a.kind === 'room'}
                    {@const current = room?.id === a.room_id}
                    {@const canJoin = peer && m.from === peer && roomLive.hasChatInvite(a.room_id, peer)}
                    <button class="att room-card" class:link={current || !!canJoin} disabled={disabled || !(current || canJoin)}
                      onclick={() => { if (roomLive.openFromChat(a.room_id, peer ?? '')) onopenroom() }}>
                      <span class="ava"><Icon name="headphones" size={17} /></span>
                      <span class="tt"><b>{a.title}</b><small>{mine ? windowsRoomText('Приглашение отправлено') : t('Приглашение в комнату')}</small></span>
                      {#if current || canJoin}<span class="join">{current ? t('Открыть') : t('Войти')}</span>{/if}
                    </button>
                  {:else}
                    <div class="att link" role="button" tabindex="0" onclick={() => runAttachment(a)} onkeydown={(e) => attKey(e, a)}>
                      <Cover url={a.cover_url} size={44} />
                      <span class="tt"><b>{a.title}</b><small>{t('Плейлист')}</small></span>
                    </div>
                  {/if}
                {/each}
              {/if}
              <span class="foot">
                {timeOf(m.sent_at)}{#if m.edited_at} · {t('изменено')}{/if}
                {#if thread && seenByPeer(thread, m, me)} · <Icon name="check" size={12} />{/if}
                {#if !m.deleted}
                  <span class="tools">
                    <button aria-label={t('Ответить')} title={t('Ответить')} onclick={() => startReply(m)}><Icon name="reply" size={13} /></button>
                    {#if canEdit(m, me, Date.now()) && m.text}
                      <button aria-label={t('Изменить')} title={t('Изменить')} onclick={() => startEdit(m)}><Icon name="pencil" size={13} /></button>
                    {/if}
                    {#if canDelete(m, me)}
                      <button aria-label={t('Удалить')} title={t('Удалить')} onclick={() => remove(m)}><Icon name="trash" size={13} /></button>
                    {/if}
                  </span>
                {/if}
              </span>
            </div>
          {/each}
        </div>
      {/each}
    </div>

    {#if !thread}
      <!-- ни один чат не выбран — писать некуда -->
    {:else if lock}
      <!-- мут — до срока: вместо поля ввода честная строка -->
      <div class="locked"><Icon name="lock" size={14} /><span>{lock}</span></div>
    {:else}
    <div class="composer">
      {#if composer.replyTo || composer.editing}
        <div class="context">
          <Icon name={composer.editing ? 'pencil' : 'reply'} size={13} />
          <span>{composer.editing ? t('Правка сообщения') : (replyPreview(byId.get(composer.replyTo ?? '')) ?? '')}</span>
          <button aria-label={t('Отмена')} onclick={cancel}><Icon name="x" size={13} /></button>
        </div>
      {/if}
      {#if composer.attached.length}
        <div class="context">
          {#each composer.attached as a, i (i)}
            <span class="chipatt">
              <Icon name="music" size={12} />{a.title}
              <button aria-label={t('Убрать')} onclick={() => (composer.attached = composer.attached.filter((_, j) => j !== i))}><Icon name="x" size={12} /></button>
            </span>
          {/each}
        </div>
      {/if}
      <div class="input">
        <button class="mini press" disabled={!player.current || !!composer.editing} aria-label={t('Прикрепить, что играет')} title={t('Прикрепить, что играет')} onclick={attachCurrent}>
          <Icon name="music" size={16} />
        </button>
        {#if player.current && !composer.editing}
          <button class="mini press" disabled={!shareMoment} aria-label={t('Поделиться моментом')}
            title={shareMoment ? t('Поделиться моментом') : t('Версия или длительность трека отличается')} onclick={appendMoment}>
            <Icon name="clock" size={16} />
          </button>
        {/if}
        <textarea bind:this={field} bind:value={composer.text} rows="1" placeholder={t('Сообщение…')} onkeydown={onkey}></textarea>
        <button class="send press" aria-label={t('Отправить')} title={t('Отправить')} onclick={submit}><Icon name="send" size={16} /></button>
      </div>
    </div>
    {/if}
  </section>
</div>

<style>
  .locked {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    margin: var(--sp-2);
    padding: var(--sp-3);
    border-radius: var(--radius-l);
    background: var(--surface-1);
    color: var(--text-3);
    font-size: calc(var(--fs-2) * var(--fs, 1));
  }
  .ava.grp {
    background: color-mix(in srgb, var(--accent) 22%, var(--surface-1));
    color: var(--accent);
  }
  .chat {
    display: grid;
    grid-template-columns: 260px minmax(0, 1fr);
    gap: 16px;
    min-height: 460px;
  }
  @media (max-width: 760px) {
    .chat {
      grid-template-columns: 1fr;
    }
  }
  .card {
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
  }
  .threads {
    padding: 8px;
    align-self: start;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .th {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 8px;
    border-radius: var(--radius-m);
    text-align: left;
    color: inherit;
    transition: background var(--fast) var(--ease);
  }
  .th:hover {
    background: var(--hover);
  }
  .th.on {
    background: var(--accent-soft);
  }
  .ava {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text-2);
    font-weight: 700;
  }
  .tt {
    display: flex;
    flex-direction: column;
    min-width: 0;
    flex: 1;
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
  .tt small {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .dot {
    min-width: 20px;
    height: 20px;
    padding: 0 6px;
    border-radius: 10px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: 11px;
    font-weight: 700;
    display: grid;
    place-items: center;
  }
  .feed {
    display: flex;
    flex-direction: column;
    min-height: 0;
    max-height: 70vh;
    min-width: 0;
  }
  .room-head, .room-confirm {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 10px 14px;
    border-bottom: 1px solid var(--border);
  }
  .room-confirm {
    flex-wrap: wrap;
    background: var(--plate);
  }
  .room-confirm .tt { min-width: 120px; }
  .room-card { text-align: left; color: inherit; }
  .room-card:disabled { cursor: default; }
  .listen, .join {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 7px;
  }
  .listen {
    padding: 8px 13px;
    border-radius: 999px;
    background: var(--plate);
    color: var(--text);
    font-weight: 600;
    font-size: calc(13px * var(--fs, 1));
  }
  .listen:hover:not(:disabled), .listen.on { background: var(--hover); }
  .listen:disabled, .join:disabled { opacity: .55; cursor: default; }
  .scroll {
    flex: 1;
    overflow-y: auto;
    padding: 16px;
    display: flex;
    flex-direction: column;
    gap: 14px;
  }
  .run {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 4px;
    max-width: 78%;
  }
  .run.mine {
    align-self: flex-end;
    align-items: flex-end;
  }
  .author {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
    padding: 0 4px;
  }
  .msg {
    position: relative;
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 8px 12px;
    border-radius: 14px;
    background: var(--surface-2);
  }
  .mine .msg {
    background: var(--accent-soft);
  }
  .msg p {
    margin: 0;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    user-select: text;
  }
  .msg.deleted i {
    color: var(--text-3);
  }
  .quote {
    display: flex;
    align-items: center;
    gap: 6px;
    padding-left: 8px;
    border-left: 2px solid var(--border-strong);
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .att {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 240px;
    padding: 6px;
    border-radius: var(--radius-m);
    background: var(--plate);
    border: 1px solid var(--card-line);
  }
  .att.link {
    cursor: pointer;
    transition: background var(--fast) var(--ease);
  }
  .att.link:hover {
    background: var(--hover);
  }
  .mini {
    display: grid;
    place-items: center;
    width: 30px;
    height: 30px;
    flex-shrink: 0;
    border-radius: 50%;
    color: var(--text-2);
    transition: background var(--fast) var(--ease);
  }
  .mini:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .mini:disabled {
    opacity: 0.4;
  }
  .join {
    height: 30px;
    padding: 0 14px;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 600;
    font-size: calc(13px * var(--fs, 1));
  }
  .foot {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    color: var(--text-3);
    font-size: 11px;
  }
  .tools {
    display: inline-flex;
    gap: 2px;
    margin-left: 6px;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .msg:hover .tools,
  .tools:focus-within {
    opacity: 1;
  }
  .tools button {
    display: grid;
    place-items: center;
    width: 22px;
    height: 22px;
    border-radius: 6px;
    color: var(--text-3);
  }
  .tools button:hover {
    background: var(--hover);
    color: var(--text);
  }
  .composer {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 10px 12px 12px;
    border-top: 1px solid var(--border);
  }
  .context {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
  }
  .context > span:not(.chipatt) {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .context button {
    display: grid;
    place-items: center;
    color: var(--text-3);
  }
  .chipatt {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    height: 24px;
    padding: 0 8px;
    border-radius: 999px;
    background: var(--surface-2);
  }
  .input {
    display: flex;
    align-items: flex-end;
    gap: 6px;
  }
  textarea {
    flex: 1;
    resize: none;
    min-height: 36px;
    max-height: 120px;
    padding: 8px 12px;
    border-radius: 18px;
    border: 1px solid var(--border-strong);
    background: var(--surface-1);
    color: var(--text);
    font: inherit;
    field-sizing: content;
  }
  textarea:focus {
    outline: none;
    border-color: var(--accent);
  }
  .send {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--accent);
    color: var(--accent-ink);
  }
</style>
