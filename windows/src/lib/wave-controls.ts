export const WAVE_FILTER_EMPTY = 'Мало совпадений. Попробуй другой язык или жанр'

export const discoveryChoices = [
  { id: 'low', title: 'Свой круг', detail: 'В основном те, кого ты уже слушаешь' },
  { id: 'medium', title: 'Вперемешку', detail: 'Привычные исполнители и немного открытий' },
  { id: 'high', title: 'Открытия', detail: 'Больше новых имён и смежных жанров' },
] as const
export const languageChoices = [
  { id: 'any', title: 'Любой язык' }, { id: 'en', title: 'Английский' }, { id: 'ru', title: 'Русский' },
] as const
export const genreChoices = [{ id: 'any', title: 'Любой жанр' }, { id: 'rap', title: 'Рэп и хип-хоп' }] as const

export type Discovery = (typeof discoveryChoices)[number]['id']
export type TrackLanguage = (typeof languageChoices)[number]['id']
export type TrackGenre = (typeof genreChoices)[number]['id']

export function waveChoices(discovery: unknown, language: unknown, genre: unknown) {
  return {
    discovery: (discovery === 'low' || discovery === 'high' ? discovery : 'medium') as Discovery,
    track_language: (language === 'en' || language === 'ru' ? language : 'any') as TrackLanguage,
    genre: (genre === 'rap' ? 'rap' : 'any') as TrackGenre,
  }
}

export function waveChoiceKey(mode: string, value: ReturnType<typeof waveChoices>) {
  return [mode, value.discovery, value.track_language, value.genre].join(':')
}

/** A→B→A: старый A был запрошен раньше, даже если сам выбор снова совпадает. */
export class WavePickRevision {
  private key: string | null = null
  private value = 0

  observe(next: string): number {
    if (this.key !== next) {
      this.key = next
      this.value++
    }
    return this.value
  }
}
