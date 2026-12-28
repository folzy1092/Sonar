<script lang="ts">
  import { isMac } from '../../lib/desktop-platform'
  import { t, tn } from '../../lib/i18n.svelte'
  // Приложение → Общее (SETTINGS_NEXT «Общее»): «Сеть» (офлайн-режим, docs/OFFLINE.md), язык и платформа,
  // медиатека, запуск.
  // «О приложении» — отдельный пункт меню (About.svelte). «Продолжить с прошлого раза» и «Авто похожие» —
  // в Плеере, в блоке очереди.
  import { onMount } from 'svelte'
  import SyncRow from './SyncRow.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import Select from '../../components/settings/Select.svelte'
  import SettingsProfile from './SettingsProfile.svelte'
  import Card from '../../components/settings/Card.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { api } from '../../lib/api'
  import { ACCOUNT_SERVICES, byId, type ServiceId, type ServiceKey } from '../../lib/services'
  import { ICONS, uniquifyIds } from '../../lib/service-icons'
  import { searchableServices } from '../../lib/unified-search'
  import { wave } from '../../player/my-wave.svelte'
  import { offline } from '../../lib/offline.svelte'

  const LANGUAGES = [
    { id: 'ru' as const, label: 'Русский', flag: 'ru' },
    { id: 'en' as const, label: 'English', flag: 'en' },
    { id: 'uk' as const, label: 'Українська', flag: 'uk' },
    { id: 'es' as const, label: 'Español', flag: 'es' },
    { id: 'de' as const, label: 'Deutsch', flag: 'de' },
    { id: 'pl' as const, label: 'Polski', flag: 'pl' },
  ]

  const serviceName = (id: ServiceId) => (id === 'ym' ? t('Яндекс') : t(byId(id)?.name ?? id))
  /** Цветной знак сервиса для капсулы; id внутри svg — свои у каждой строки (две строки со знаками). */
  const serviceSvg = (id: ServiceId, row: string) => {
    const svg = ICONS[id]?.plain
    return svg ? uniquifyIds(svg, `general-${row}`) : undefined
  }

  import { autostart } from './autostart.svelte'
  onMount(() => {
    const refresh = () => { void autostart.read() }
    refresh()
    if (!isMac) return
    window.addEventListener('focus', refresh)
    return () => window.removeEventListener('focus', refresh)
  })

  // счётчик отрезанных запросов (offline.rs): пока режим включён и страница открыта — раз в пару секунд
  const BLOCKED_POLL_MS = 2000
  let blocked = $state(0)
  $effect(() => {
    if (!offline.on) return
    const read = () =>
      api
        .offlineBlocked()
        .then((n) => (blocked = n))
        .catch((e) => console.warn('офлайн: счётчик не прочитался', e))
    read()
    const timer = setInterval(read, BLOCKED_POLL_MS)
    return () => clearInterval(timer)
  })

  function setPlatform(v: ServiceKey) {
    settings.set('general.platform', v)
    // порция волны подбиралась под старую платформу
    void wave.prefetch(true)
  }

</script>

<SettingsProfile />

<Card title={t('Сеть')}>
  <Switch
    title={t('Офлайн-режим')}
    hint={t('Sonar не выходит в интернет и показывает только скачанные и локальные треки. Для роуминга и слабой сети')}
    on={offline.on}
    onchange={(v) => offline.set(v)}
  />
  {#if offline.on}
    <p class="avail">{t('Доступно офлайн')}: {offline.refs.size} {tn(offline.refs.size, ['трек', 'трека', 'треков'])}</p>
    <p class="avail">{t('Запросов заблокировано с включения: {n}', { n: blocked })}</p>
  {/if}
  <Switch
    title={t('Предлагать офлайн-режим')}
    hint={t('Пропала сеть: одна плашка с кнопкой. Сам режим не включается')}
    on={settings.get('general.offline_suggest')}
    onchange={(v) => settings.set('general.offline_suggest', v)}
  />
</Card>

<Card>
  <Select
    title={t('Язык')}
    hint={t('Язык интерфейса')}
    value={settings.get('general.language')}
    options={LANGUAGES}
    onchange={(v) => settings.set('general.language', v)}
  />
  <Choice
    title={t('Платформа')}
    hint={t('Откуда главная берёт Sonar Mix и рекомендации')}
    value={settings.get('general.platform')}
    options={ACCOUNT_SERVICES.filter((s) => s.caps.similar).map((s) => ({
      id: s.key,
      label: serviceName(s.id),
      svg: serviceSvg(s.id, 'platform'),
    }))}
    onchange={setPlatform}
  />
  <Choice
    title={t('Поиск сначала в')}
    hint={t('Чьи результаты единого поиска стоят сверху')}
    value={settings.get('search.preferred')}
    options={searchableServices().map((id) => ({ id, label: serviceName(id), svg: serviceSvg(id, 'search') }))}
    onchange={(v) => settings.set('search.preferred', v)}
  />
</Card>

<Card title={t('Медиатека')}>
  <Choice
    title={t('Добавление')}
    hint={t('Куда добавлять новые треки в плейлистах')}
    value={settings.get('general.add_position')}
    options={[
      { id: 'start', label: t('В начало') },
      { id: 'end', label: t('В конец') },
    ]}
    onchange={(v) => settings.set('general.add_position', v)}
  />
  <SyncRow />
</Card>

<Card title={t('Запуск')}>
  <Switch title={t('Автозапуск')}
    hint={autostart.phase === 'loading' ? t('Загрузка…') : autostart.phase === 'saving' ? t('Сохраняю…')
      : autostart.phase === 'read-error' ? t('Не удалось проверить') : isMac ? t('При входе в macOS Sonar откроется в строке меню') : t('При входе в Windows, Sonar запустится в трее')}
    on={autostart.on} disabled={['loading','saving','read-error'].includes(autostart.phase)} onchange={(v) => autostart.change(v)} />
  {#if autostart.phase === 'read-error'}
    <button class="press" onclick={() => autostart.read()}>{t('Повторить')}</button>
  {:else if autostart.phase === 'write-error' || autostart.phase === 'persist-error'}
    <p class="avail" role="status">{t('Не удалось сохранить настройки')}</p>
    <button class="press" onclick={() => autostart.phase === 'persist-error' ? autostart.retrySave() : autostart.retryWrite()}>{t('Повторить')}</button>
  {/if}
  <Switch title={isMac ? t('Скрывать окно при закрытии') : t('Сворачивать в трей')} hint={t('Крестик прячет окно, музыка играет дальше')} on={settings.get('system.tray')} onchange={(v) => settings.set('system.tray', v)} />
  <Choice
    title={t('Экономия ресурсов')}
    hint={t('Когда упрощать эффекты, чтобы не нагружать компьютер')}
    wide
    value={settings.get('system.power_saving')}
    options={[
      { id: 'off', label: t('Выключено') },
      { id: 'minimized', label: t('При сворачивании') },
      { id: 'background', label: t('В фоне') },
    ]}
    onchange={(v) => settings.set('system.power_saving', v)}
  />
</Card>

<style>
  .avail {
    margin: 0;
    padding: 2px 0 11px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
</style>
