// Время для слов песни в режиме клипа. Три разных числа, их нельзя путать:
// - `startSec` (controller.ts `ClipVideo`) — с какой секунды встройка открыла ролик при возврате на экран. Плеер YouTube
//   после этого сообщает абсолютное время ролика (`currentTime`), где `startSec` уже учтён — второй раз не вычитаем;
// - `introSec` — с какой секунды ролика начинается сама песня (вступление клипа). Неизвестно — 0, подстройка в меню
//   видео, хранится на этом устройстве для пары «запись + ролик»;
// - `offsetSec` — пользовательский сдвиг текста (`lyrics.offset`, меню текста), как и без клипа.
// Пример спеки: песня начинается на 12 с клипа, клип на 22 с → строка для 10 с песни (до сдвига текста).

/** Секунда песни по секунде ролика. */
export const songSec = (videoSec: number, introSec: number) => videoSec - introSec
/** Секунда ролика для секунды песни (клик по строке, перемотка по песне). */
export const videoSecFor = (song: number, introSec: number) => Math.max(0, song + introSec)

/** Время для выбора строки: источник — видео (если оно ведёт) или музыка Sonar, плюс сдвиг текста. */
export function lyricSec(src: { video: boolean; videoSec: number; introSec: number; sonarSec: number }, offsetSec: number): number {
  return (src.video ? songSec(src.videoSec, src.introSec) : src.sonarSec) + offsetSec
}

export const INTRO_STEP = 0.5
export const INTRO_MAX = 600
const INTRO_ENTRIES = 200
export type IntroMemory = Record<string, number>

const KEY = /^[a-z]+:[\w-]{1,64}\|[\w-]{11}$/u

/** Разбор сохранённого: только ключи «ref|id ролика» и числа в пределах ±10 минут; лишнее выбрасывается. */
export function readIntro(raw: unknown): IntroMemory {
  const out: IntroMemory = {}
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return out
  let n = 0
  for (const [k, v] of Object.entries(raw)) {
    if (n >= INTRO_ENTRIES) break
    if (!KEY.test(k) || typeof v !== 'number' || !Number.isFinite(v) || Math.abs(v) > INTRO_MAX || v === 0) continue
    out[k] = Math.round(v * 10) / 10
    n++
  }
  return out
}

/** Новая подстройка: 0 — удалить; свежая — в конец, самые старые вытесняются. */
export function setIntro(raw: unknown, key: string, sec: number): IntroMemory {
  const memory = readIntro(raw)
  delete memory[key]
  if (!KEY.test(key)) return memory
  const v = Math.round(Math.max(-INTRO_MAX, Math.min(INTRO_MAX, sec)) * 10) / 10
  if (v !== 0) memory[key] = v
  const keys = Object.keys(memory)
  for (const k of keys.slice(0, Math.max(0, keys.length - INTRO_ENTRIES))) delete memory[k]
  return memory
}

/** «0:12», «−0:03». */
export function formatIntro(sec: number): string {
  const a = Math.abs(sec)
  const m = Math.floor(a / 60), s = a - m * 60
  const ss = Number.isInteger(s) ? String(s).padStart(2, '0') : s.toFixed(1).padStart(4, '0')
  return `${sec < 0 ? '−' : ''}${m}:${ss}`
}
