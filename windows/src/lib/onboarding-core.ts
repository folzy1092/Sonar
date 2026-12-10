// Ядро первого запуска (docs/ONBOARDING.md §2–4): кому что показывать, список подсказок, ключи настроек.
// Чистая логика, без Tauri и Svelte. Правила менять в обоих местах (+ onboarding.fixture.json): iPhone —
// `ios/Sonar/Core/Onboarding/OnboardingCore.swift`, оба теста гоняют один и тот же `onboarding.fixture.json`.

/** Поток пройден или пропущен на этом устройстве. Локальный ключ, не синкается. */
export const ONBOARDING_DONE_KEY = 'onboarding.done'
/** Какие подсказки уже показаны (JSON-список id). Локальный ключ, не синкается. */
export const ONBOARDING_TIPS_KEY = 'onboarding.tips'

export type TipId = 'search' | 'mix' | 'library' | 'player' | 'settings' | 'sync'

export interface OnboardingTip {
  id: TipId
  title: string
  text: string
}

/**
 * Подсказки шага 3 в фиксированном порядке (≤ 6). Тексты — обычные русские литералы: слой подсказок (Э3)
 * оборачивает `title` и `text` в `t()` при показе, как и остальные строки интерфейса.
 */
export const ONBOARDING_TIPS: readonly OnboardingTip[] = [
  { id: 'search', title: 'Поиск', text: 'Ищет сразу по всем подключённым сервисам, результаты идут одним списком.' },
  { id: 'mix', title: 'Sonar Mix', text: 'Своя волна под настроение. Дизлайк подсказывает ей, что тебе не подходит.' },
  { id: 'library', title: 'Любимые и плейлисты', text: 'Свои списки из разных сервисов. Плейлисты сервисов можно перенести к себе.' },
  { id: 'player', title: 'Плеер', text: 'Тексты песен, свой звук для каждого трека и очередь.' },
  { id: 'settings', title: 'Настройки', text: 'Качество звука, переходы между треками, тема под обложку и сведение.' },
  { id: 'sync', title: 'Синк и пульт', text: 'iPhone и ПК видят одно и то же, а телефон работает пультом для ПК.' },
]

export const TIP_IDS: readonly TipId[] = ONBOARDING_TIPS.map((tip) => tip.id)

export type StartStep = 'account' | 'service' | 'tipsOffer' | 'tips' | 'none'

export interface StartInput {
  /** Человек вошёл в аккаунт Sonar. */
  signedIn: boolean
  /** Сервер ответил на запуске. Нет — поток начнётся при следующем запуске. */
  serverReachable: boolean
  /** Аккаунт только что зарегистрирован в этом потоке. */
  isNewAccount: boolean
  /** Сколько сервисов подключено: локально или по `GET /services/credentials`. */
  connectedServices: number
  /** Значение `onboarding.done`. */
  done: boolean
  /** Включён офлайн-режим: вход и подключение сервисов недоступны, поток начнётся после выхода из него. */
  offline: boolean
}

/** С какого шага начинать (§3). `none` — ничего не показывать. */
export function startStep(input: StartInput): StartStep {
  if (input.offline) return 'none'
  if (!input.signedIn) return input.serverReachable ? 'account' : 'none'
  // пройдено на устройстве — только для старого аккаунта; новый аккаунт получает весь поток (§3)
  if (input.done && !input.isNewAccount) return 'none'
  const hasService = input.connectedServices >= 1
  if (!hasService) return 'service'
  return input.isNewAccount ? 'tips' : 'tipsOffer'
}

/** Шаг 2: «Дальше» появляется, когда подключён хотя бы один сервис. */
export function canContinueFromService(connected: number): boolean {
  return connected >= 1
}

/** Следующая не показанная подсказка, чей элемент сейчас на экране. Невидимые пропускаются; нет — `null`. */
export function nextTip(seen: readonly string[], visible: (id: TipId) => boolean): TipId | null {
  const shown = new Set(seen)
  return TIP_IDS.find((id) => !shown.has(id) && visible(id)) ?? null
}

/** Новый список показанных подсказок: без дублей, исходный не меняется. */
export function markSeen(seen: readonly string[], id: string): string[] {
  return seen.includes(id) ? [...seen] : [...seen, id]
}

/** «Пропустить»: значение для `onboarding.done`. */
export function skipAll(): boolean {
  return true
}

/** Разбор сохранённого `onboarding.tips`: мусор — пустой список, неизвестные id и дубли отбрасываются. */
export function parseSeenTips(raw: string | null | undefined): string[] {
  if (!raw) return []
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    return []
  }
  if (!Array.isArray(parsed)) return []
  const known = new Set<string>(TIP_IDS)
  const result: string[] = []
  for (const item of parsed) {
    if (typeof item === 'string' && known.has(item) && !result.includes(item)) result.push(item)
  }
  return result
}
