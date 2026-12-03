// Свои теги настроения на треке («Бег», «Работа», «Ночь»…) — меню трека и условие умного плейлиста.
// Хранит и взвешивает Rust (`store/track_moods.rs`, `wave.rs` `mood_score`), iPhone — `Core/Library/TrackMoods.swift`.
// Ключи и какие настроения Sonar Mix они подходят — **менять во всех трёх местах**.
import { t } from './i18n.svelte'

export const MOOD_KEYS = ['run', 'work', 'night', 'sleep', 'chill', 'sad', 'party'] as const
export type MoodKey = (typeof MOOD_KEYS)[number]

/** Каким настроениям Sonar Mix (`wave.mode`) подходит тег — зеркало `modes_of` в Rust. */
export const MOOD_MODES: Record<MoodKey, readonly string[]> = {
  run: ['hard', 'fun'],
  work: ['focus'],
  night: ['night'],
  sleep: ['sleep'],
  chill: ['calm'],
  sad: ['sad'],
  party: ['fun', 'popular'],
}

export const isMoodKey = (v: string): v is MoodKey => (MOOD_KEYS as readonly string[]).includes(v)

/** Подпись тега. */
export function moodLabel(key: MoodKey): string {
  switch (key) {
    case 'run':
      return t('тег::Бег')
    case 'work':
      return t('тег::Работа')
    case 'night':
      return t('тег::Ночь')
    case 'sleep':
      return t('тег::Сон')
    case 'chill':
      return t('тег::Отдых')
    case 'sad':
      return t('тег::Грусть')
    case 'party':
      return t('тег::Вечеринка')
  }
}

/** Только известные ключи, без повторов, в порядке `MOOD_KEYS`. */
export const normalizeMoods = (keys: readonly string[]): MoodKey[] => MOOD_KEYS.filter((k) => keys.includes(k))

/** Новый набор после клика по тегу: был — снять, не было — поставить. */
export const toggleMood = (keys: readonly string[], key: MoodKey): MoodKey[] =>
  normalizeMoods(keys.includes(key) ? keys.filter((k) => k !== key) : [...keys, key])
