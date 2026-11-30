<script lang="ts">
  // Интеграции → Приложения (переделано по референсу владельца 2026-11-16): у каждой группы — знак
  // сервиса. Discord: состояние (подключён / ожидание Discord), главный переключатель, параметры
  // отображения вместе с кнопками профиля «Слушать в Sonar» и «Скачать Sonar». OBS — ссылка с токеном:
  // скопировать, новая ссылка, выключить плашку. Ключ API (API.md §7) — для selfbot и своих скриптов:
  // один на аккаунт, общий с ботом, живёт на сервере; без входа в аккаунт группы нет.
  import Icon from '../../components/Icon.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import Select from '../../components/settings/Select.svelte'
  import Group from '../../components/settings/Group.svelte'
  import Webhooks from '../../components/settings/Webhooks.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { api, errorText } from '../../lib/api'
  import { toast } from '../../lib/toast.svelte'
  import { onMount } from 'svelte'
  import { t } from '../../lib/i18n.svelte'
  import { account, type ApiKey } from '../../lib/account.svelte'
  import { maskKey, maskTokenUrl } from '../../lib/accounts'
  import { offline } from '../../lib/offline.svelte'
  import { obsSourceSize } from '../../lib/obs-feed'

  let obs = $state<{ url: string; ok: boolean }>({ url: '', ok: true })
  let copied = $state(false)
  /** Токен в ссылке OBS виден только по «глазу» — чтобы не засветить его на стриме или скриншоте. */
  let obsShown = $state(false)
  let discord = $state<{ enabled: boolean; connected: boolean } | null>(null)
  let tokenSpin = $state(0)

  let apiKey = $state<ApiKey | null>(null)
  let keyFailed = $state(false)
  let keyBusy = $state(false)
  let keyCopied = $state(false)

  const discordOn = $derived(settings.get('integrations.discord.enabled'))
  const keyReady = $derived(account.signedIn && !offline.on)

  onMount(() => {
    api.obsStatus().then((s) => (obs = s)).catch(() => {})
    if (keyReady) account.apiKey().then((k) => (apiKey = k)).catch(() => (keyFailed = true))
    // состояние Discord — раз в 2 с, пока открыт раздел (Discord могут запустить прямо сейчас)
    const poll = () => api.discordStatus().then((s) => (discord = s)).catch(() => {})
    void poll()
    const timer = setInterval(poll, 2000)
    return () => clearInterval(timer)
  })

  async function copyObs() {
    try {
      await navigator.clipboard.writeText(obs.url)
      copied = true
      setTimeout(() => (copied = false), 1600)
    } catch {
      toast.show(obs.url)
    }
  }

  async function newToken() {
    tokenSpin++
    try {
      obs = await api.obsNewToken()
      toast.show(t('Новая ссылка — старая больше не работает'))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async function keyAction(run: () => Promise<ApiKey | void>, done: string) {
    keyBusy = true
    try {
      apiKey = (await run()) ?? { key: null, created_at: null }
      keyFailed = false
      toast.show(done)
    } catch (e) {
      toast.show(errorText(e))
    } finally {
      keyBusy = false
    }
  }

  async function copyKey() {
    if (!apiKey?.key) return
    try {
      await navigator.clipboard.writeText(apiKey.key)
      keyCopied = true
      setTimeout(() => (keyCopied = false), 1600)
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }

  function dropToken() {
    settings.set('obs.token', '')
    obs = { ...obs, url: '' }
    toast.show(t('Плашка выключена — нажми ↻, чтобы получить новую ссылку'))
  }
</script>

{#snippet discordIcon()}<span class="brand discord"><Icon name="discord" size={18} filled /></span>{/snippet}
{#snippet obsIcon()}<span class="brand obs"><Icon name="obs" size={18} /></span>{/snippet}

<Group title="Discord RPC" icon={discordIcon}>
  <div class="state" class:on={discord?.connected && discordOn} class:wait={discordOn && !discord?.connected}>
    <span class="dot"></span>
    <div>
      <b>
        {#if !discordOn}{t('Выключено')}{:else if discord?.connected}{t('Discord подключён')}{:else}{t('Ожидание Discord…')}{/if}
      </b>
      <small>
        {#if !discordOn}{t('Включи активность, чтобы друзья видели, что ты слушаешь')}{:else if discord?.connected}{t('Статус «Слушает» обновляется вместе с треком')}{:else}{t('Запусти Discord на этом компьютере — Sonar подключится сам')}{/if}
      </small>
    </div>
  </div>
  <Switch title={t('Активность в Discord')} hint={t('Показывать в профиле, что ты слушаешь')} on={discordOn} onchange={(v) => settings.set('integrations.discord.enabled', v)} />
</Group>

<div class="sub" class:dim={!discordOn}>
  <Group title={t('Параметры отображения')}>
    <div class="card">
      <Select
        title={t('Формат статуса')}
        hint={t('Что видно в заголовке «Слушает …»')}
        value={settings.get('integrations.discord.status_format')}
        options={[
          { id: 'artist', label: t('Исполнитель (по умолчанию)') },
          { id: 'title', label: t('Название трека') },
          { id: 'artist_title', label: t('Исполнитель — Трек') },
          { id: 'title_artist', label: t('Трек — Исполнитель') },
          { id: 'app', label: 'Sonar' },
        ]}
        onchange={(v) => settings.set('integrations.discord.status_format', v)}
      />
      <Switch title={t('Шкала времени трека')} hint={t('Прошедшее и оставшееся время')} on={settings.get('integrations.discord.progress')} onchange={(v) => settings.set('integrations.discord.progress', v)} />
      <Switch title={t('Обложка трека')} hint={t('Обложка альбома в карточке активности')} on={settings.get('integrations.discord.cover')} onchange={(v) => settings.set('integrations.discord.cover', v)} />
      <Switch title={t('Мини-фото артиста')} hint={t('Маленький значок в углу обложки')} on={settings.get('integrations.discord.artist_photo')} onchange={(v) => settings.set('integrations.discord.artist_photo', v)} />
      <Switch title={t('Показывать при паузе')} hint={t('Статус остаётся со значком паузы')} on={settings.get('integrations.discord.show_paused')} onchange={(v) => settings.set('integrations.discord.show_paused', v)} />
      <Switch title={t('Кнопка «Слушать в Sonar»')} hint={t('Ссылка на этот трек в Sonar')} on={settings.get('integrations.discord.button_listen')} onchange={(v) => settings.set('integrations.discord.button_listen', v)} />
      <Switch title={t('Кнопка «Скачать Sonar»')} hint={t('Ссылка на последнюю версию приложения')} on={settings.get('integrations.discord.button_download')} onchange={(v) => settings.set('integrations.discord.button_download', v)} />
    </div>
  </Group>
</div>

<Group title="OBS Studio" icon={obsIcon}>
  {#if obs.url}
    <div class="secret">
      <div class="link selectable">{obsShown ? obs.url : maskTokenUrl(obs.url)}</div>
      <button class="sq" aria-label={obsShown ? t('Скрыть токен') : t('Показать токен')} title={obsShown ? t('Скрыть токен') : t('Показать токен')}
        aria-pressed={obsShown} onclick={() => (obsShown = !obsShown)}>
        <Icon name={obsShown ? 'eyeOff' : 'eye'} size={15} />
      </button>
    </div>
  {:else}
    <div class="link off">{t('Плашка выключена — нажми ↻, чтобы получить ссылку')}</div>
  {/if}
  {#if !obs.ok}
    <p class="warn">{t('Порт 53119 занят другой программой — закрой её и перезапусти Sonar.')}</p>
  {/if}
  <div class="tools">
    <button class="copy" class:done={copied} disabled={!obs.url} onclick={copyObs}>
      {#key copied}<span class="swap">{copied ? t('Скопировано') : t('Скопировать')} <Icon name={copied ? 'check' : 'copy'} size={15} /></span>{/key}
    </button>
    <button class="sq" aria-label={t('Новая ссылка')} title={t('Новая ссылка (старая перестанет работать)')} onclick={newToken}>
      <span class="spin" style:rotate="{tokenSpin * 360}deg"><Icon name="refresh" size={15} /></span>
    </button>
    <button class="sq" aria-label={t('Выключить плашку')} title={t('Выключить плашку')} disabled={!obs.url} onclick={dropToken}>
      <Icon name="trash" size={15} />
    </button>
  </div>
  <Choice
    title={t('Стиль плашки')}
    hint={t('Как оверлей: карточка с обложкой, капсула или тонкая строка')}
    wide
    value={settings.get('obs.style')}
    options={[
      { id: 'card', label: t('Карточка') },
      { id: 'island', label: t('Остров') },
      { id: 'strip', label: t('Полоска') },
    ]}
    onchange={(v) => settings.set('obs.style', v)}
  />
  <Switch
    title={t('Строка текста')}
    hint={t('Текущая строка синхронного текста под названием, как караоке')}
    on={settings.get('obs.lyrics')}
    onchange={(v) => settings.set('obs.lyrics', v)}
  />
  <Switch
    title={t('Только когда играет')}
    hint={t('Плавно убирать плашку со стрима, когда трек остановлен')}
    on={settings.get('obs.hide_paused')}
    onchange={(v) => settings.set('obs.hide_paused', v)}
  />
</Group>

<Group title={t('Как подключить в OBS?')}>
  <ol>
    <li><i>1</i> {t('В OBS добавьте источник «Браузер»')}</li>
    <li><i>2</i> {t('Вставьте скопированную ссылку в поле «URL»')}</li>
    <li><i>3</i> {t('Укажите размер: ширина {w}, высота {h}', obsSourceSize(settings.get('obs.style'), settings.get('obs.lyrics')))}</li>
  </ol>
</Group>

{#snippet keyIcon()}<span class="brand obs"><Icon name="key" size={18} /></span>{/snippet}

<Group title={t('Ключ API')} icon={keyIcon}>
  <p class="about">{t('Для selfbot и своих скриптов: «Сейчас играет» по адресу ниже. Это тот же ключ, что в боте.')}</p>
  {#if !keyReady}
    <div class="link off">{offline.on ? t('В офлайн-режиме ключ недоступен') : t('Войди в аккаунт Sonar, чтобы получить ключ')}</div>
  {:else if keyFailed}
    <div class="link off">{t('Сервер Sonar не ответил — попробуй позже')}</div>
  {:else if apiKey?.key}
    <div class="link selectable">{maskKey(apiKey.key)}</div>
    <div class="link selectable">{account.server}/oauth/now</div>
    <div class="tools">
      <button class="copy" class:done={keyCopied} onclick={copyKey}>
        {#key keyCopied}<span class="swap">{keyCopied ? t('Скопировано') : t('Скопировать ключ')} <Icon name={keyCopied ? 'check' : 'copy'} size={15} /></span>{/key}
      </button>
      <button class="sq" aria-label={t('Новый ключ')} title={t('Новый ключ (старый перестанет работать)')} disabled={keyBusy}
        onclick={() => keyAction(() => account.newApiKey(), t('Новый ключ — старый больше не работает'))}>
        <Icon name="refresh" size={15} />
      </button>
      <button class="sq" aria-label={t('Удалить ключ')} title={t('Удалить ключ')} disabled={keyBusy}
        onclick={() => keyAction(() => account.deleteApiKey(), t('Ключ удалён'))}>
        <Icon name="trash" size={15} />
      </button>
    </div>
  {:else if apiKey}
    <div class="tools">
      <button class="copy" disabled={keyBusy} onclick={() => keyAction(() => account.newApiKey(), t('Ключ создан'))}>
        {t('Создать ключ')} <Icon name="key" size={15} />
      </button>
    </div>
  {/if}
</Group>

{#snippet hookIcon()}<span class="brand obs"><Icon name="link" size={18} /></span>{/snippet}

<Group title={t('Вебхуки')} icon={hookIcon}>
  <Webhooks />
</Group>

<style>
  .about {
    margin: 0 0 6px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .brand {
    display: grid;
    place-items: center;
  }
  .brand.discord {
    color: #5865f2;
  }
  .brand.obs {
    color: var(--text-2);
  }
  .state {
    display: flex;
    align-items: center;
    gap: 12px;
    margin: 4px 0 6px;
    padding: 12px 14px;
    border-radius: 14px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    transition: border-color var(--normal) var(--ease);
  }
  .state div {
    display: grid;
  }
  .state b {
    font-size: calc(13px * var(--fs, 1));
  }
  .state small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .dot {
    flex: none;
    width: 10px;
    height: 10px;
    border-radius: 50%;
    background: var(--text-3);
    transition: background var(--normal) var(--ease);
  }
  .state.on {
    border-color: color-mix(in srgb, var(--online) 35%, transparent);
  }
  .state.on .dot {
    background: var(--online);
  }
  .state.wait .dot {
    background: #f5b942;
    animation: wait 1.4s ease-in-out infinite;
  }
  @keyframes wait {
    50% {
      opacity: 0.3;
      scale: 0.7;
    }
  }
  .sub {
    transition: opacity var(--normal) var(--ease);
  }
  .sub.dim {
    opacity: 0.45;
  }
  .card {
    padding: 4px 14px;
    border-radius: 16px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
  }
  .link.off {
    color: var(--text-3);
    font-style: italic;
  }
  .spin {
    display: grid;
    transition: rotate 0.6s var(--ease);
  }
  .secret {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .secret .link {
    flex: 1;
    min-width: 0;
  }
  .link {
    padding: 11px 14px;
    border-radius: 10px;
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .tools {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin: 6px 0 4px;
  }
  .copy,
  .sq {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    height: 36px;
    border-radius: 10px;
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
  }
  .copy {
    flex: 1;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .copy:hover,
  .sq:hover {
    background: var(--hover);
    color: var(--text);
  }
  .copy:active,
  .sq:active {
    transform: scale(0.97);
  }
  .copy.done {
    color: var(--text);
  }
  .swap {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    animation: tab-in var(--normal) var(--ease);
  }
  .warn {
    margin: 6px 0 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--danger);
  }
  .sq {
    width: 36px;
  }
  button:disabled {
    cursor: default;
    opacity: 0.6;
  }
  ol {
    margin: 4px 0 0;
    padding: 0;
    list-style: none;
    display: flex;
    flex-direction: column;
    gap: 10px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
  }
  li {
    display: flex;
    align-items: center;
    gap: 10px;
  }
  li i {
    display: grid;
    place-items: center;
    width: 20px;
    height: 20px;
    border-radius: 50%;
    background: var(--surface-3);
    font-style: normal;
    font-size: calc(11px * var(--fs, 1));
    font-weight: 600;
  }
</style>
