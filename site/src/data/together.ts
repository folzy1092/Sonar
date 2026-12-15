// Таблица «Сервисы те же, плеер один» на главной: что есть у Sonar и у самих сервисов. Проверено 2026-12-15 по справкам и
// новостям сервисов (источники — docs/SITE.md §3.5). Что подтвердить не удалось, в таблицу не берём: эквалайзер и кроссфейд
// (источники расходятся), перевод текстов (у Spotify есть с февраля 2026, у остальных неизвестно), сообщения, приложение
// для Windows у SoundCloud. Строку про свой каталог и права на музыку владелец убрал 2026-12-15: пользователям это знать незачем (юридическое — в политике и условиях).
// Про Sonar каждое утверждение подтверждено в docs/CONTEXT.md и коде приложения.
// Тексты — русские ключи словарей (`t(text)` в компоненте; тест переводов собирает их из `COMPARE_ROWS`).

export const COMPARE_COLUMNS = ['sonar', 'sc', 'ym', 'yt', 'sp'] as const
export type CompareColumn = (typeof COMPARE_COLUMNS)[number]

export interface CompareRow {
  readonly text: string
  /** Есть ли возможность у каждого столбца: пропущенное значение тест не пропустит. */
  readonly has: Readonly<Record<CompareColumn, boolean>>
}

const only = (sonar: boolean, others: boolean): Readonly<Record<CompareColumn, boolean>> => ({
  sonar,
  sc: others,
  ym: others,
  yt: others,
  sp: others,
})

export const COMPARE_ROWS: readonly CompareRow[] = [
  { text: 'Поиск сразу по всем сервисам', has: only(true, false) },
  { text: 'Один плейлист и одна очередь из разных сервисов', has: only(true, false) },
  { text: 'Запасной трек из другого сервиса, если исходный недоступен', has: only(true, false) },
  // у Spotify скорость только у подкастов и аудиокниг (в мае 2026 нашли пробу для музыки, выпуска нет); у Яндекс Музыки
  // и YouTube Music для треков встроенной нет; у SoundCloud только расширения браузера
  { text: 'Скорость воспроизведения для музыки', has: only(true, false) },
  { text: 'Реверберация и 3D-эффект (в Sonar Deep)', has: only(true, false) },
  // у SoundCloud текста в плеере нет: в описании трека его пишет автор
  { text: 'Текст песни в плеере', has: { sonar: true, sc: false, ym: true, yt: true, sp: true } },
]
