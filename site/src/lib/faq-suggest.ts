// Подсказка «Может, ответ уже есть» над формой обращения (docs/WEB_ACCOUNT.md Э12): пока человек пишет текст,
// подбираем до трёх вопросов из FAQ сайта. Без сервера и без поиска по смыслу: слова текста сверяются со словами
// вопроса и ответа по началу слова, чтобы «оплатил» находил «оплата», а «пароля» — «пароль».
import { normalize } from './faq'

/** Вопрос FAQ для подбора: `id` — якорь на `/faq#id`, `q` — вопрос, `body` — начало ответа простым текстом. */
export interface FaqEntry {
  readonly id: string
  readonly q: string
  readonly body: string
}

export const MAX_SUGGESTIONS = 3
/** Сколько первых букв слова считаем его основой. */
const STEM = 5
const MIN_WORD = 4
/** Совпадение в вопросе весит втрое больше, чем в ответе. */
const QUESTION_WEIGHT = 3
/** Минимум очков, чтобы показать вопрос: одно слово из вопроса или три из ответа. */
const MIN_SCORE = 3

/** Слова, которые есть в любом обращении и ничего не говорят о теме. */
const STOP = new Set(
  [
    // ru
    'пишет', 'писал', 'очень', 'просто', 'можно', 'нужно', 'хочу', 'могу', 'почему', 'когда', 'чтобы', 'также',
    'меня', 'мной', 'мне', 'моей', 'свой', 'этот', 'этого', 'этой', 'есть', 'была', 'было', 'были', 'будет',
    'если', 'после', 'перед', 'такое', 'такой', 'потом', 'уже', 'ещё', 'снова', 'опять', 'вообще', 'теперь',
    'привет', 'здравствуйте', 'пожалуйста', 'спасибо', 'помогите', 'помоги', 'работает', 'делать', 'сделать',
    // en
    'this', 'that', 'with', 'have', 'does', 'what', 'when', 'where', 'there', 'about', 'please', 'thanks', 'hello', 'would', 'could', 'should',
  ].map((w) => normalize(w)),
)

const stem = (w: string): string => (w.length > STEM ? w.slice(0, STEM) : w)

/** Основы значимых слов текста без повторов. */
export function stems(text: string): string[] {
  const out = new Set<string>()
  for (const w of normalize(text).split(' ')) {
    if ([...w].length >= MIN_WORD && !STOP.has(w)) out.add(stem(w))
  }
  return [...out]
}

/** До `limit` самых подходящих вопросов под текст обращения; лучшие сверху, при равенстве — в порядке FAQ. Пустой или
 *  слишком общий текст — пусто. */
export function suggestFaq(text: string, entries: readonly FaqEntry[], limit = MAX_SUGGESTIONS): FaqEntry[] {
  const words = stems(text)
  if (words.length === 0) return []
  const scored = entries.map((entry, order) => {
    const inQuestion = new Set(stems(entry.q))
    const inBody = new Set(stems(entry.body))
    let score = 0
    for (const w of words) score += inQuestion.has(w) ? QUESTION_WEIGHT : inBody.has(w) ? 1 : 0
    return { entry, order, score }
  })
  return scored
    .filter((x) => x.score >= MIN_SCORE)
    .sort((a, b) => b.score - a.score || a.order - b.order)
    .slice(0, Math.max(0, limit))
    .map((x) => x.entry)
}
