<script lang="ts">
  // Интеграции → Вебхуки (docs/PACK_2.md §8, API.md «Вебхуки»): до трёх адресов, на которые сервер шлёт POST,
  // когда трек начался или попал в Любимые. Адрес проверяет сервер (только https, без внутренних адресов);
  // секрет подписи показываем один раз — сразу после создания.
  import Icon from '../Icon.svelte'
  import { account } from '../../lib/account.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { errorText } from '../../lib/api'
  import { toast } from '../../lib/toast.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { lastResult, parseWebhook, parseWebhooks, shortUrl, WEBHOOK_EVENTS, type Webhook, type WebhookEvent } from '../../lib/webhooks'

  const EVENT_LABEL: Record<WebhookEvent, string> = {
    'track.started': 'Трек начался',
    'track.liked': 'Лайк',
  }

  let list = $state<Webhook[]>([])
  let max = $state(3)
  let failed = $state(false)
  let loaded = $state(false)
  let busy = $state<string | null>(null)
  let url = $state('')
  let events = $state<WebhookEvent[]>(['track.started'])
  let secret = $state<{ id: string; value: string } | null>(null)
  let secretCopied = $state(false)
  // удаление — в два клика, как у плейлиста: первый взводит кнопку, второй удаляет; взвод гаснет сам
  let armed = $state<string | null>(null)
  let armTimer: ReturnType<typeof setTimeout> | undefined
  const ARM_MS = 3000
  $effect(() => () => clearTimeout(armTimer))

  const ready = $derived(account.signedIn && !offline.on)

  $effect(() => {
    if (!ready) return
    account
      .webhooks()
      .then((raw) => {
        const parsed = parseWebhooks(raw)
        list = parsed.items
        max = parsed.max
        failed = false
      })
      .catch(() => (failed = true))
      .finally(() => (loaded = true))
  })

  function toggle(e: WebhookEvent) {
    events = events.includes(e) ? events.filter((x) => x !== e) : [...events, e]
  }

  async function add() {
    const target = url.trim()
    if (!target || !events.length || busy) return
    busy = 'add'
    try {
      const raw = await account.addWebhook(target, events)
      const hook = parseWebhook(raw)
      if (hook) list = [...list, hook]
      if (hook && typeof raw.secret === 'string') secret = { id: hook.id, value: raw.secret }
      url = ''
      toast.show(t('Вебхук добавлен'))
    } catch (e) {
      toast.show(errorText(e))
    } finally {
      busy = null
    }
  }

  async function test(id: string) {
    busy = id
    try {
      const out = await account.testWebhook(id)
      const hook = parseWebhook(out.webhook)
      if (hook) list = list.map((w) => (w.id === id ? hook : w))
      toast.show(out.ok ? t('Доставлено') : t('Не доставлено — смотри ответ ниже'))
    } catch (e) {
      toast.show(errorText(e))
    } finally {
      busy = null
    }
  }

  function arm(id: string) {
    clearTimeout(armTimer)
    armed = id
    armTimer = setTimeout(() => (armed = null), ARM_MS)
  }

  async function remove(id: string) {
    if (armed !== id) return arm(id)
    clearTimeout(armTimer)
    armed = null
    busy = id
    try {
      await account.deleteWebhook(id)
      list = list.filter((w) => w.id !== id)
      if (secret?.id === id) secret = null
      toast.show(t('Вебхук удалён'))
    } catch (e) {
      toast.show(errorText(e))
    } finally {
      busy = null
    }
  }

  async function copySecret() {
    if (!secret) return
    try {
      await navigator.clipboard.writeText(secret.value)
      secretCopied = true
      setTimeout(() => (secretCopied = false), 1600)
    } catch {
      toast.show(t('Не скопировалось — выдели секрет и скопируй вручную'))
    }
  }

  function resultText(w: Webhook): string {
    const r = lastResult(w)
    switch (r.kind) {
      case 'never':
        return t('Ещё не отправлялся')
      case 'ok':
        return t('Доставлено · HTTP {n}', { n: r.status })
      case 'redirect':
        return t('Редирект {n} — по редиректам не ходим', { n: r.status })
      case 'http':
        return t('Сервер ответил {n}', { n: r.status })
      case 'timeout':
        return t('Не ответил за 5 с')
      case 'blocked':
        return t('Адрес ведёт во внутреннюю сеть')
      case 'network':
        return t('Не соединился')
    }
  }
</script>

<p class="about">{t('Sonar шлёт POST на твой адрес, когда трек начался или ты поставил лайк — для Home Assistant, Discord и своих скриптов. Тело подписано секретом (X-Sonar-Signature).')}</p>
{#if !ready}
  <div class="row off">{offline.on ? t('В офлайн-режиме вебхуки недоступны') : t('Войди в аккаунт Sonar, чтобы добавить вебхук')}</div>
{:else if failed}
  <div class="row off">{t('Сервер Sonar не ответил — попробуй позже')}</div>
{:else if loaded}
  {#each list as w (w.id)}
    {@const r = lastResult(w)}
    <div class="hook" class:dead={!w.enabled}>
      <div class="head">
        <span class="url selectable" title={t('Адрес скрыт — в нём бывает ключ получателя')}>{shortUrl(w.url)}</span>
        {#if w.discord}<span class="tag">Discord</span>{/if}
        <button class="sq" aria-label={t('Проверить')} title={t('Отправить тестовое событие')} disabled={busy !== null} onclick={() => test(w.id)}>
          <Icon name="send" size={15} />
        </button>
        <button class="sq" class:armed={armed === w.id} aria-label={armed === w.id ? t('Точно удалить?') : t('Удалить вебхук')} title={armed === w.id ? t('Точно удалить?') : t('Удалить вебхук')} disabled={busy !== null} onclick={() => remove(w.id)}>
          <Icon name="trash" size={15} />
        </button>
      </div>
      <small class="meta">
        {w.events.map((e) => t(EVENT_LABEL[e])).join(' · ')}
        · <span class:bad={r.kind !== 'ok' && r.kind !== 'never'}>{resultText(w)}</span>
      </small>
      {#if !w.enabled}
        <small class="warn">{t('Выключен после 20 неудач подряд — нажми «Проверить», чтобы включить')}</small>
      {/if}
      {#if secret?.id === w.id}
        <div class="secret">
          <span class="row selectable">{secret.value}</span>
          <button class="copy" class:done={secretCopied} onclick={copySecret}>
            {#key secretCopied}<span class="swap">{secretCopied ? t('Скопировано') : t('Скопировать секрет')} <Icon name={secretCopied ? 'check' : 'copy'} size={15} /></span>{/key}
          </button>
        </div>
        <small class="meta">{t('Секрет показывается один раз — сохрани его там, где проверяешь подпись')}</small>
      {/if}
    </div>
  {/each}
  {#if list.length < max}
    <form class="add" onsubmit={(e) => { e.preventDefault(); void add() }}>
      <input class="row field" type="url" inputmode="url" spellcheck="false" maxlength="500" placeholder="https://…" aria-label={t('Адрес вебхука')} bind:value={url} />
      <div class="events" role="group" aria-label={t('События')}>
        {#each WEBHOOK_EVENTS as e (e)}
          <button type="button" class="chip" class:on={events.includes(e)} aria-pressed={events.includes(e)} onclick={() => toggle(e)}>
            {#if events.includes(e)}<Icon name="check" size={13} />{/if}{t(EVENT_LABEL[e])}
          </button>
        {/each}
        <button type="submit" class="copy" disabled={busy !== null || !url.trim() || !events.length}>
          {t('Добавить вебхук')} <Icon name="plus" size={15} />
        </button>
      </div>
    </form>
  {:else}
    <small class="meta">{t('Вебхуков — не больше {n}', { n: max })}</small>
  {/if}
{/if}

<style>
  .about {
    margin: 0 0 6px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .row {
    padding: 11px 14px;
    border-radius: 10px;
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .row.off {
    opacity: 0.8;
  }
  .hook {
    display: grid;
    gap: var(--sp-1);
    margin: var(--sp-1) 0 var(--sp-2);
    padding: 10px 12px;
    border-radius: 12px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    animation: tab-in var(--normal) var(--ease);
    transition: border-color var(--normal) var(--ease);
  }
  .hook.dead {
    border-color: color-mix(in srgb, var(--danger) 40%, transparent);
  }
  .head {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }
  .url {
    flex: 1;
    min-width: 0;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .tag {
    padding: 2px 8px;
    border-radius: 999px;
    background: var(--surface-3);
    font-size: calc(11px * var(--fs, 1));
    color: var(--text-2);
  }
  .meta {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .bad,
  .warn {
    color: var(--danger);
  }
  .warn {
    font-size: calc(12px * var(--fs, 1));
  }
  .secret {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    margin-top: var(--sp-1);
  }
  .secret .row {
    flex: 1;
    min-width: 0;
    color: var(--text);
    background: var(--surface-3);
  }
  .add {
    display: grid;
    gap: var(--sp-2);
    margin: var(--sp-1) 0;
  }
  .field {
    border: 1px solid var(--card-line);
    color: var(--text);
    outline: none;
    transition: border-color var(--fast) var(--ease);
  }
  .field:focus {
    border-color: color-mix(in srgb, var(--accent) 60%, transparent);
  }
  .events {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--sp-2);
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    border: 1px solid var(--card-line);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .chip:hover {
    background: var(--hover);
  }
  .chip.on {
    background: var(--press);
    color: var(--text);
  }
  .chip:active,
  .copy:active,
  .sq:active {
    transform: scale(0.97);
  }
  .copy,
  .sq {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-2);
    height: var(--ctl-s);
    border-radius: 10px;
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .copy {
    flex: 1;
    padding: 0 var(--sp-3);
  }
  .sq {
    flex: none;
    width: var(--ctl-s);
  }
  .sq.armed {
    color: var(--danger);
    border-color: color-mix(in srgb, var(--danger) 50%, transparent);
  }
  .copy:hover,
  .sq:hover {
    background: var(--hover);
    color: var(--text);
  }
  .swap {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-2);
    animation: tab-in var(--normal) var(--ease);
  }
  button:disabled {
    cursor: default;
    opacity: 0.6;
  }
</style>
