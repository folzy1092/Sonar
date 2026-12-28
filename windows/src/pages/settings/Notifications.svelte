<script lang="ts">
  // Аккаунт → Уведомления (SETTINGS_NEXT «Уведомления»): живая лента — заявки в друзья с «Принять / Отклонить»,
  // реакции друзей и предложенные треки за неделю (`friends.incoming`, `inbox.items`). Без входа и в офлайне — пусто.
  import { isMac } from '../../lib/desktop-platform'
  import { macNotificationState, type NotificationState } from '../../lib/mac-notifications'
  import { onMount, untrack } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import Group from '../../components/settings/Group.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { newReleases } from '../../lib/new-releases.svelte'
  import { account } from '../../lib/account.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { friends } from '../../lib/friends.svelte'
  import { inbox } from '../../lib/inbox.svelte'
  import { eventSections, type InboxItem } from '../../lib/inbox-core'
  import { trackMenu } from '../../lib/menu.svelte'
  import { inboxTrack } from '../../lib/catalog-track'
  import { onDestroy } from 'svelte'
  import { agoText } from '../../lib/update-core'
  import { errorText } from '../../lib/api'
  import { toast } from '../../lib/toast.svelte'
  import { router } from '../../app/router.svelte'

  let permission = $state<NotificationState>('off')
  let saving = $state(false)
  let check = 0
  async function readPermission(enabled?: boolean) {
    if (saving) return
    const revision = ++check
    saving = enabled !== undefined
    const result = await macNotificationState(enabled)
    if (revision !== check) return
    permission = result
    saving = false
  }
  onMount(() => {
    if (!isMac) return
    const refresh = () => { void readPermission() }
    refresh()
    window.addEventListener('focus', refresh)
    return () => window.removeEventListener('focus', refresh)
  })

  const live = $derived(account.signedIn && !offline.on)
  const events = $derived(live ? eventSections(inbox.items, inbox.clock) : [])
  let missing = $state('')
  let resolving = $state('')
  let seq = 0
  onDestroy(() => { seq++ })
  async function inspect(item: InboxItem, button: HTMLButtonElement) {
    const request = ++seq, session = account.sessionGeneration
    const owner = account.user?.id, server = account.server
    const current = () => request === seq && live && session === account.sessionGeneration
      && owner === account.user?.id && server === account.server && inbox.items.some(row => row.id === item.id && row.track?.ref === ref)
    const ref = item.track?.ref ?? ''
    missing = ''
    resolving = item.id
    const track = await inboxTrack(ref).catch(() => undefined)
    if (request === seq) resolving = ''
    if (!current()) return
    if (!track?.available || track.ref !== ref) { missing = item.id; return }
    const rect = button.getBoundingClientRect()
    trackMenu.open({ track }, rect.left, rect.bottom)
  }
  const quiet = $derived(!friends.incoming.length && !events.length)

  // `untrack`: `inbox.load` читает и пишет `inbox.items` — без него эффект перезапускается на каждый ответ
  $effect(() => {
    void account.user?.id
    void account.server
    void account.sessionGeneration
    seq++
    missing = resolving = ''
    if (!live) return
    untrack(() => {
      void friends.refresh()
      void inbox.load()
    })
  })

  async function act(run: () => Promise<unknown>, done?: string) {
    try {
      await run()
      if (done) toast.show(done)
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  const who = (u: { username: string; display_name: string }) => u.display_name || u.username
</script>

{#if isMac}
  <Group title={t('Уведомления')}>
    <Switch title={t('Уведомления macOS')}
      hint={permission === 'denied' ? t('Разреши уведомления для Sonar в настройках macOS')
        : permission === 'unavailable' ? t('Уведомления доступны в установленном приложении Sonar')
        : t('Когда Sonar на фоне, показывать сообщения, реакции и новинки без имён и текста переписки')}
      on={permission === 'on'} disabled={saving || permission === 'unavailable' || permission === 'denied'}
      onchange={(value) => void readPermission(value)} />
  </Group>
{/if}

<!-- ядро само проверяет любимых исполнителей, вход не нужен -->
<Group title={t('Новинки исполнителей')} hint={t('Колокольчик справа сверху')}>
  <Switch
    title={t('Новинки исполнителей')}
    hint={t('Если у исполнителя, на которого ты подписан или чьи треки лайкаешь, вышел трек, сингл или альбом, покажем при запуске и раз в 3 часа')}
    on={settings.get('notify.releases')}
    onchange={(v) => {
      settings.set('notify.releases', v)
      if (v) void newReleases.check()
    }}
  />
</Group>

<Group title={t('Сообщения')}>
  <Switch
    title={t('Сообщения в Telegram, когда Sonar закрыт')}
    hint={t('Бот пришлёт начало сообщения друга. Выключи, и останутся только сообщения в самом Sonar.')}
    on={settings.get('notify.messages')}
    onchange={(v) => settings.set('notify.messages', v)}
  />
  <Switch
    title={t('Реакции друзей на твой трек')}
    hint={t('Тост в Sonar, а когда Sonar закрыт, сообщение бота в Telegram.')}
    on={settings.get('notify.reactions')}
    onchange={(v) => settings.set('notify.reactions', v)}
  />
</Group>

{#if quiet}
  <div class="empty">
    <span class="bell" aria-hidden="true"><Icon name="bell" size={26} /></span>
    <b>{t('Пока тихо')}</b>
    <small>
      {#if offline.on}{t('В офлайне уведомления не приходят')}
      {:else if !account.signedIn}{t('Войди в аккаунт Sonar: сюда придут заявки в друзья, реакции и треки от друзей')}
      {:else}{t('Здесь появятся заявки в друзья, реакции и треки, которые тебе предложили друзья')}{/if}
    </small>
  </div>
{:else}
  <ul class="feed" use:cascade>
    {#each friends.incoming as r (r.id)}
      <li>
        <span class="ic"><Icon name="user2" size={17} /></span>
        <span class="txt">
          <b><button class="name" onclick={() => router.go('user', r.user.username)}>{who(r.user)}</button></b>
          <small>{t('Хочет добавить тебя в друзья')} · {agoText(r.created_at)}</small>
        </span>
        <button class="pill primary" onclick={() => act(() => friends.accept(r.id), t('Теперь вы друзья'))}>{t('Принять')}</button>
        <button class="pill" onclick={() => act(() => friends.decline(r.id))}>{t('Отклонить')}</button>
      </li>
    {/each}
    {#each events as section (section.kind)}
      <li class="section"><b>{section.kind === 'reaction' ? t('Реакции друзей на твой трек') : t('Предложили мне')}</b></li>
      {#each section.rows as i (i.id)}
        <li class="event">
          <span class="ic">{#if i.kind === 'reaction'}{i.emoji}{:else}<Icon name="music" size={17} />{/if}</span>
          <span class="txt">
            <b><button class="name" onclick={() => router.go('user', i.from.username)}>{who(i.from)}</button></b>
            <small>{agoText(i.created_at)}{#if !i.read_at} · {t('Новое')}{/if}</small>
            <button class="name subject" aria-busy={resolving === i.id} onclick={(e) => inspect(i, e.currentTarget)}>
              {i.track ? i.track.title + ' — ' + i.track.artist : t('Объект больше недоступен')}
            </button>
            {#if missing === i.id}
              <small role="status">{t('Объект больше недоступен')}</small>
              <button class="name subject" onclick={(e) => {
                e.currentTarget.closest('li')?.querySelector<HTMLButtonElement>('button.subject')?.focus()
                missing = ''
              }}>{t('Назад')}</button>
            {/if}
          </span>
          {#if !i.read_at}
            <button class="pill" onclick={() => act(() => inbox.markRead(i))}>{t('Отметить прочитанным')}</button>
          {/if}
        </li>
      {/each}
    {/each}
  </ul>
{/if}

<style>
  .empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    margin-top: 18px;
    padding: 28px 20px 26px;
    border-radius: 14px;
    background: var(--surface-2);
    text-align: center;
  }
  .bell {
    display: grid;
    place-items: center;
    width: 54px;
    height: 54px;
    margin-bottom: 6px;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text-2);
    animation: ring 2.6s var(--ease) 0.4s 1 both;
  }
  .empty b {
    font-size: calc(15px * var(--fs, 1));
  }
  .empty small {
    max-width: 380px;
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.45;
    color: var(--text-3);
  }
  .feed {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    margin: 18px 0 0;
    padding: 0;
    list-style: none;
  }
  .feed li {
    display: flex;
    align-items: center;
    gap: 11px;
    min-width: 0;
    padding: 11px 12px;
    border-radius: 12px;
    background: var(--surface-2);
  }
  .feed li.section { background: none; padding-inline: 0; }
  .feed li.event { flex-wrap: wrap; }
  .event .txt { flex-basis: min(160px, 65%); overflow-wrap: anywhere; }
  .subject { text-align: start; min-height: var(--ctl-s); }
  .name {
    font: inherit;
    color: inherit;
  }
  .name:hover {
    text-decoration: underline;
  }
  .pill {
    flex: none;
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
  .ic {
    display: grid;
    flex: none;
    place-items: center;
    width: 34px;
    height: 34px;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text-2);
  }
  .txt {
    flex: 1;
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }
  .txt b {
    font-size: calc(13px * var(--fs, 1));
  }
  .txt small {
    font-size: calc(11.5px * var(--fs, 1));
    line-height: 1.35;
    color: var(--text-3);
  }
  @keyframes ring {
    0%,
    100% {
      transform: rotate(0);
    }
    8% {
      transform: rotate(14deg);
    }
    16% {
      transform: rotate(-12deg);
    }
    24% {
      transform: rotate(8deg);
    }
    32% {
      transform: rotate(-5deg);
    }
    40% {
      transform: rotate(0);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bell {
      animation: none;
    }
  }
</style>
