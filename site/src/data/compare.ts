// Блок «Чего нет у других» на главной: чем Sonar отличается от самих сервисов. Каждое утверждение про Sonar подтверждено
// в docs/CONTEXT.md и коде приложения; про чужие сервисы — только то, что вписано ниже (владелец 2026-12-13).
// Спорное (эквалайзер, кроссфейд, тексты, цена, реклама, импорт) сюда не добавлять: проверить нечем.
// Тексты — русские ключи словарей (`t(text)` в компоненте; список ключей для теста переводов — `COMPARE_ROWS`).

export const COMPARE_COLUMNS = ['sonar', 'sc', 'sp', 'ym'] as const
export type CompareColumn = (typeof COMPARE_COLUMNS)[number]

export interface CompareRow {
  readonly text: string
  /** Есть ли возможность у каждого столбца: пропуск значения тест не пропустит. */
  readonly has: Readonly<Record<CompareColumn, boolean>>
}

export const COMPARE_ROWS: readonly CompareRow[] = [
  {
    text: 'Поиск сразу по SoundCloud, Яндекс Музыке, YouTube Music и Spotify',
    has: { sonar: true, sc: false, sp: false, ym: false },
  },
  {
    text: 'Треки из разных сервисов в одном плейлисте и одной очереди',
    has: { sonar: true, sc: false, sp: false, ym: false },
  },
  {
    text: 'Запасной трек из другого сервиса, если исходный недоступен',
    has: { sonar: true, sc: false, sp: false, ym: false },
  },
  {
    // у Spotify и Яндекс Музыки скорость только у подкастов и книг, у SoundCloud встроенной нет
    text: 'Скорость воспроизведения для музыки (slowed / sped up)',
    has: { sonar: true, sc: false, sp: false, ym: false },
  },
  {
    text: 'Реверберация и 3D-эффект для любого трека (в Sonar Deep)',
    has: { sonar: true, sc: false, sp: false, ym: false },
  },
]
