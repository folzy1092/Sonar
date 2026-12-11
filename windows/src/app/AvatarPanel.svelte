<script lang="ts">
  // Панель по клику на аватар (Э5г): друзья (кто слушает — сверху), сообщения, чаты, комната, внизу «Мой профиль» и «Сообщество».
  // Живёт недолго: данные тянем при открытии (не чаще раза в 30 с), без интервала. Закрывается Esc, кликом мимо (кнопка-якорь не «мимо»:
  // её клик сам переключает) и выбором любого пункта.
  import { untrack } from 'svelte'
  import UserFace from '../components/UserFace.svelte'
  import Icon from '../components/Icon.svelte'
  import { pop } from '../lib/motion'
  import { friends } from '../lib/friends.svelte'
  import { dmLive } from '../lib/dm/dm-live.svelte'
  import { groups } from '../lib/groups/groups-live.svelte'
  import { GROUP_TITLES, threadOf } from '../lib/groups/groups-core'
  import { timeline, type DMMessage } from '../lib/dm/dm-core'
  import { roomLive } from '../lib/rooms/room-live.svelte'
  import { account } from '../lib/account.svelte'
  import { offline } from '../lib/offline.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { router } from './router.svelte'
  import { lang, t, tn } from '../lib/i18n.svelte'
  import { friendRows, PANEL_ROWS, PANEL_WIDTH, panelPosition, stamp, type PanelPlacement, type PanelPos } from './avatar-panel'

  /** Не чаще раза в это время тянем данные при открытии панели, мс. */
  const LOAD_EVERY_MS = 30_000
  /** Транзиции: откуда выезжает панель (px по вертикали) и откуда растёт. */
  const MOTION: Record<PanelPlacement, { y: number; origin: string }> = {
    below: { y: -6, origin: 'top right' },
    above: { y: 6, origin: 'bottom right' },
    right: { y: 0, origin: 'center left' },
    left: { y: 0, origin: 'center right' },
  }

  /** Переносит узел в body: иначе панель оказывается внутри stacking context родителя (например .island) и уходит под плеер. */
  function portal(node: HTMLElement) {
    document.body.appendChild(node)
    return { destroy: () => node.remove() }
  }

  let {
    open,
    anchor,
    placement,
    onclose,
  }: { open: boolean; anchor: HTMLElement | undefined; placement: PanelPlacement; onclose: () => void } = $props()

  let panel: HTMLElement | undefined = $state()
  let pos = $state<PanelPos | null>(null)

  const usable = $derived(account.signedIn && !offline.on && !(account.checked && !account.reachable))
  const me = $derived(account.user?.username ?? '')
  const people = $derived(usable ? friendRows(friends.now, friends.list) : [])
  // чат комнаты (room_id, peer = null) в «Сообщениях» не нужен: он в разделе «Комната»
  const threads = $derived(
    usable ? dmLive.threads.filter((th) => !th.room_id).slice(0, PANEL_ROWS).map((th) => ({ th, last: timeline(dmLive.messages, th.id).at(-1) ?? null, unread: dmLive.unreadOf(th.id) })) : [],
  )
  const chats = $derived(
    usable
      ? groups.chats.slice(0, PANEL_ROWS).map((g) => ({ g, last: timeline(groups.messages, threadOf(g.id)).at(-1) ?? g.last, unread: groups.unreadOf(g.id, me) }))
      : [],
  )
  const room = $derived(roomLive.room)
  const roomTitle = $derived.by(() => {
    const host = room?.members.find((m) => m.username === room.host)
    const name = host?.display_name || host?.username
    return name ? t('Комната {name}', { name }) : t('Моя комната')
  })
  const invites = $derived(usable ? roomLive.invites.slice(0, PANEL_ROWS) : [])
  const notice = $derived(
    !account.signedIn ? t('Нужен вход') : account.checked && !account.reachable ? t('Сервер Sonar не отвечает') : offline.on ? t('Офлайн-режим') : '',
  )

  let lastLoad = 0

  function place() {
    if (!anchor) return
    pos = panelPosition(anchor.getBoundingClientRect(), placement, { width: window.innerWidth, height: window.innerHeight }, PANEL_WIDTH)
  }

  $effect(() => {
    if (!open) return
    place()
  })
  $effect(() => {
    if (!open || !usable) return
    untrack(() => {
      if (!dmLive.loaded) void dmLive.load()
      const at = Date.now()
      if (at - lastLoad < LOAD_EVERY_MS) return
      lastLoad = at
      void groups.load()
      void friends.loadNow()
      if (friends.list === null) void friends.refresh()
    })
  })

  // Фокус — в панель, чтобы Esc и Tab работали с неё, а не с того, что было под курсором.
  $effect(() => {
    if (open && panel) panel.focus({ preventScroll: true })
  })

  function onkey(e: KeyboardEvent) {
    if (!open || e.key !== 'Escape') return
    onclose()
    anchor?.focus()
  }

  function outside(e: PointerEvent) {
    if (!open || !panel) return
    const target = e.target as Node
    if (panel.contains(target) || anchor?.contains(target)) return
    onclose()
  }

  function pick(action: () => void) {
    action()
    onclose()
  }

  const openChat = (id: string) => pick(() => {
    dmLive.active = id
    router.go('social', 'chat')
  })
  const nameOf = (u: string) => dmLive.names.get(u) ?? u
  const preview = (m: DMMessage) => m.text.trim() || (m.attachments[0]?.kind === 'track' ? '🎵 ' + t('Трек') : t('Вложение'))
  const dmLine = (m: DMMessage | null) => (m ? (m.deleted ? t('Сообщение удалено') : `${m.from === me ? t('Ты') + ': ' : ''}${preview(m)}`) : t('Пока пусто'))
  const groupLine = (m: DMMessage | null) =>
    m ? (m.deleted ? t('Сообщение удалено') : `${m.from === me ? t('Ты') : (groups.authors.get(m.from)?.display_name ?? m.from)}: ${preview(m)}`) : t('Пока пусто')
  const inviterName = (u: string) => friends.now.find((f) => f.user.username === u)?.user.display_name ?? nameOf(u)
</script>

<svelte:window onpointerdown={outside} onresize={() => open && place()} onkeydown={onkey} />

{#if open && pos}
  <div
    class="panel"
    use:portal
    tabindex="-1"
    role="dialog"
    aria-label={t('Друзья и сообщения')}
    bind:this={panel}
    style:left="{pos.left}px"
    style:top={pos.top === null ? null : `${pos.top}px`}
    style:bottom={pos.bottom === null ? null : `${pos.bottom}px`}
    style:max-height="{pos.maxHeight}px"
    style:width="{PANEL_WIDTH}px"
    style:transform-origin={MOTION[placement].origin}
    in:pop={{ y: MOTION[placement].y }}
    out:pop={{ y: MOTION[placement].y }}
  >
    <div class="body app-scroll">
      {#if !usable}
        <p class="notice">{notice}</p>
      {:else}
        {#if people.length}
          <section>
            <h3>{t('Друзья')}</h3>
            {#each people as f (f.user.username)}
              <button class="row" onclick={() => pick(() => router.go('user', f.user.username))}>
                <UserFace url={f.user.avatar_url} name={f.user.display_name} size={36} />
                <span class="meta">
                  <b>{f.user.display_name}</b>
                  {#if f.track}<small>{f.track.title} · {f.track.artist}</small>{/if}
                </span>
                {#if f.online}<span class="online" role="img" title={t('В сети')} aria-label={t('В сети')}></span>{/if}
              </button>
            {/each}
          </section>
        {/if}

        {#if threads.length}
          <section>
            <h3>
              <span>{t('Сообщения')}</span>
              {#if dmLive.unread > 0}<span class="count" title={t('Непрочитанные')}>{dmLive.unread}</span>{/if}
            </h3>
            {#each threads as c (c.th.id)}
              <button class="row" onclick={() => openChat(c.th.id)}>
                <UserFace url={null} name={nameOf(c.th.peer ?? '?')} size={36} />
                <span class="meta">
                  <b>{c.th.room_id ? t('Чат комнаты') : nameOf(c.th.peer ?? '')}</b>
                  <small>{dmLine(c.last)}</small>
                </span>
                <span class="end">
                  {#if c.last}<small>{stamp(c.last.sent_at, Date.now(), lang())}</small>{/if}
                  {#if c.unread}<span class="dot" title={t('Непрочитанные')}></span>{/if}
                </span>
              </button>
            {/each}
          </section>
        {/if}

        {#if chats.length}
          <section>
            <h3>{t('Чаты')}</h3>
            {#each chats as c (c.g.id)}
              <button class="row" onclick={() => openChat(threadOf(c.g.id))}>
                <span class="grp" aria-hidden="true"><Icon name="world" size={18} /></span>
                <span class="meta">
                  <b>{t(GROUP_TITLES[c.g.id])}</b>
                  <small>{groupLine(c.last)}</small>
                </span>
                {#if c.unread}<span class="badge" title={t('Непрочитанные')}>{c.unread}</span>{/if}
              </button>
            {/each}
          </section>
        {/if}

        <section>
          <h3>{t('Комната')}</h3>
          {#if room}
            <button class="row" onclick={() => pick(() => router.go('social', 'room'))}>
              <span class="grp" aria-hidden="true"><Icon name="group" size={18} /></span>
              <span class="meta">
                <b>{roomTitle}</b>
                <small>{room.members.length} {tn(room.members.length, ['слушает', 'слушают', 'слушают'])}</small>
              </span>
            </button>
          {:else if !invites.length}
            <button class="row" onclick={() => pick(() => router.go('social', 'room'))}>
              <span class="grp" aria-hidden="true"><Icon name="group" size={18} /></span>
              <span class="meta"><b>{t('Создать комнату')}</b></span>
            </button>
          {/if}
          {#each invites as inv (inv.room_id)}
            <div class="row invite">
              <UserFace url={null} name={inviterName(inv.from)} size={36} />
              <span class="meta">
                <b>{t('{name} зовёт в комнату', { name: inviterName(inv.from) })}</b>
              </span>
              <button
                class="join"
                onclick={() => pick(() => {
                  void roomLive.accept(inv.room_id)
                  router.go('social', 'room')
                })}
              >{t('Войти')}</button>
            </div>
          {/each}
        </section>
      {/if}
    </div>

    <div class="foot">
      <button class="act" onclick={() => pick(() => settingsPanel.show('account', 'profile'))}>
        <Icon name="user2" size={16} />{t('Мой профиль')}
      </button>
      <button class="act" onclick={() => pick(() => router.go('community'))}>
        <Icon name="world" size={16} />{t('Сообщество')}
      </button>
    </div>
  </div>
{/if}

<style>
  .panel {
    position: fixed;
    z-index: 58; /* выше всплывашки обновления (55), ниже тостов (60); панель живёт в body (portal) */
    display: flex;
    flex-direction: column;
    padding: 6px;
    border-radius: 16px;
    outline: none;
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 18px 44px rgba(0, 0, 0, 0.5);
  }
  .body {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 2px 0 4px;
  }
  section + section {
    margin-top: 6px;
  }
  h3 {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    margin: 6px var(--sp-2) var(--sp-1);
    color: var(--text-3);
    font-size: calc(11px * var(--fs, 1));
    font-weight: 600;
  }
  .count {
    color: var(--accent);
  }
  .row {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 6px var(--sp-2);
    border-radius: 10px;
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  button.row:hover {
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
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .meta b {
    font-size: calc(13px * var(--fs, 1));
  }
  .meta small,
  .end small {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .end {
    flex: none;
    display: flex;
    flex-direction: column;
    align-items: flex-end;
    gap: var(--sp-1);
  }
  .dot,
  .online {
    flex: none;
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--accent);
  }
  .online {
    background: var(--online);
  }
  .grp {
    flex: none;
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 22%, var(--surface-1));
    color: var(--accent);
  }
  .badge {
    min-width: 18px;
    padding: 0 5px;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(11px * var(--fs, 1));
    font-weight: 700;
    text-align: center;
  }
  .join {
    flex: none;
    height: 28px;
    padding: 0 var(--sp-3);
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
  }
  .notice {
    margin: 10px var(--sp-2) var(--sp-3);
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
    line-height: 1.5;
  }
  .foot {
    display: flex;
    flex-direction: column;
    gap: 2px;
    margin-top: 2px;
    padding-top: 6px;
    border-top: 1px solid var(--border-strong);
  }
  .act {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: var(--sp-2);
    border-radius: 10px;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    text-align: left;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .act:hover {
    background: var(--hover);
    color: var(--text);
  }
</style>
