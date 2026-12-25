// Панель настроек (PLATFORMS.md): слева плоская панель, а окно
// плеера уезжает вправо и поворачивается вглубь на ~15°. Другие экраны могут открыть нужный раздел.
import { action } from '../lib/actions'
import type { IconName } from '../components/icons'

export type SettingsTab = 'account' | 'subscription' | 'interface' | 'player' | 'services' | 'integrations' | 'community' | 'system'

// Названия вкладок и подразделов — по-русски: это ключи перевода, `t()` при показе (SettingsPanel),
// чтобы смена языка подхватывалась сразу.

export const TABS: { id: SettingsTab; title: string }[] = [
  { id: 'account', title: 'Аккаунт' },
  { id: 'subscription', title: 'Подписка' },
  { id: 'interface', title: 'Интерфейс' },
  { id: 'player', title: 'Плеер' },
  { id: 'services', title: 'Сервисы' },
  { id: 'integrations', title: 'Интеграции' },
  { id: 'community', title: 'Сообщество' },
  { id: 'system', title: 'Система' },
]

/** Подразделы — капсулы под вкладками. `soon` — ещё не сделано,
 *  `lock` — «В разработке» (приватность). Не делаем: Кастом/Мастерскую, прокси
 *  (CLAUDE.md). Оверлей — делаем (решение владельца 2026-11-18). Горячие клавиши — делаем (решение владельца 2026-11-17). */
export interface SettingsSub {
  id: string
  title: string
  icon: IconName
  soon?: boolean
  lock?: boolean
}

export const SUBS: Record<SettingsTab, SettingsSub[]> = {
  account: [
    { id: 'profile', title: 'Профиль', icon: 'user2' },
    { id: 'login', title: 'Вход', icon: 'shield' },
    { id: 'privacy', title: 'Приватность', icon: 'lock' },
    { id: 'notifications', title: 'Уведомления', icon: 'bell' },
    { id: 'stats', title: 'Статистика', icon: 'bars' },
  ],
  subscription: [{ id: 'plans', title: 'Sonar Deep', icon: 'waveform' }],
  interface: [
    { id: 'style', title: 'Стиль', icon: 'layout' },
    { id: 'look', title: 'Вид', icon: 'palette' },
  ],
  player: [
    { id: 'audio', title: 'Аудио', icon: 'volume' },
    { id: 'taste', title: 'Вкус', icon: 'like' },
    { id: 'view', title: 'Вид', icon: 'player' },
    { id: 'mini', title: 'Мини плеер', icon: 'music' },
    { id: 'overlay', title: 'Оверлей', icon: 'monitor' },
  ],
  services: [{ id: 'services', title: 'Сервисы', icon: 'key' }],
  integrations: [{ id: 'apps', title: 'Приложения', icon: 'stack' }],
  community: [
    { id: 'community-home', title: 'Сообщество', icon: 'world' },
    { id: 'community-eq', title: 'Эквалайзер', icon: 'equalizer' },
  ],
  system: [
    { id: 'general', title: 'Общее', icon: 'adjustments' },
    { id: 'hotkeys', title: 'Клавиши', icon: 'keyboard' },
    { id: 'remote', title: 'Пульт', icon: 'phone' },
    { id: 'update', title: 'Обновления', icon: 'download' },
    { id: 'history', title: 'История версий', icon: 'history' },
    { id: 'storage', title: 'Хранилище', icon: 'database' },
    { id: 'about', title: 'О приложении', icon: 'info' },
  ],
}

/** Боковое меню настроек (решение владельца 2026-11-18, вместо вкладок и капсул): группы с пунктами.
 *  Пункт — пара (вкладка, подраздел) из SUBS: адреса разделов те же, меню только раскладывает их иначе. */
export interface NavGroup {
  title: string
  items: { tab: SettingsTab; sub: string }[]
}

export const NAV: NavGroup[] = [
  {
    title: 'Аккаунт',
    items: [
      { tab: 'account', sub: 'login' },
      { tab: 'account', sub: 'privacy' },
      { tab: 'account', sub: 'notifications' },
      { tab: 'subscription', sub: 'plans' },
      { tab: 'account', sub: 'stats' },
      { tab: 'services', sub: 'services' },
    ],
  },
  {
    title: 'Приложение',
    items: [
      { tab: 'system', sub: 'general' },
      { tab: 'player', sub: 'audio' },
      { tab: 'player', sub: 'taste' },
      { tab: 'system', sub: 'storage' },
      { tab: 'integrations', sub: 'apps' },
      { tab: 'system', sub: 'hotkeys' },
      { tab: 'system', sub: 'remote' },
      { tab: 'community', sub: 'community-home' },
    ],
  },
  {
    title: 'Интерфейс',
    items: [
      { tab: 'interface', sub: 'style' },
      { tab: 'interface', sub: 'look' },
      { tab: 'player', sub: 'view' },
      { tab: 'player', sub: 'mini' },
      { tab: 'player', sub: 'overlay' },
    ],
  },
  {
    // сама программа: версия, обновления, ссылки (решение владельца 2026-11-24 — отдельно, под «Интерфейсом»)
    title: 'Sonar',
    items: [
      { tab: 'system', sub: 'update' },
      { tab: 'system', sub: 'history' },
      { tab: 'system', sub: 'about' },
    ],
  },
]

/** Пункт меню → его описание из SUBS. Названия внутри «Плеера» уточнены, чтобы в общем списке не было двух «Вид». */
export function navSub(tab: SettingsTab, sub: string): SettingsSub | undefined {
  const found = SUBS[tab].find((s) => s.id === sub)
  if (!found) return undefined
  if (tab === 'player' && sub === 'view') return { ...found, title: 'Плеер' }
  if (tab === 'integrations' && sub === 'apps') return { ...found, title: 'Интеграции' }
  return found
}

/** Бывшие подразделы → куда влились (2026-11-18). */
const MERGED_SUBS: Readonly<Record<string, string>> = { tabs: 'look', queue: 'view' }

/** Подраздел по умолчанию — первый рабочий. */
export const firstSub = (tab: SettingsTab) => (SUBS[tab].find((s) => !s.soon && !s.lock) ?? SUBS[tab][0]).id

class SettingsPanel {
  open = $state(false)
  tab = $state<SettingsTab>('player')
  sub = $state('audio')
  returnToEq = $state(false)
  eqJump = $state(0)

  show(tab?: SettingsTab, sub?: string) {
    action('open settings')
    if (tab && tab !== this.tab) {
      this.tab = tab
      this.sub = firstSub(tab)
    }
    // «Вкладки» влились в «Вид», «Очередь» — в «Плеер» (2026-11-18): старые ссылки ведут туда
    if (sub) this.sub = MERGED_SUBS[sub] ?? sub
    this.returnToEq = false
    this.open = true
  }

  showCommunityEq() {
    this.show('community', 'community-eq')
    this.returnToEq = true
    this.eqJump++
  }

  close() {
    this.open = false
    this.returnToEq = false
  }

  toggle() {
    if (!this.open) action('open settings')
    if (this.open) this.close()
    else this.open = true
  }
}

export const settingsPanel = new SettingsPanel()
