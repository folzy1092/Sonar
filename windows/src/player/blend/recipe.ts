// Рецепт описывает положения в долях. Пара проверяется локально, без поиска
// или загрузки. Случайная соль даёт разные отпечатки при каждом копировании.
import { editor, type LaneChoice, type Marker } from './lanes'
import { edition, type PreviewBinding } from './saved-preview'

type Markers = Record<Marker, number>
export const MAX_CODE = 256

function check(choice: LaneChoice, d: Markers) {
  const tool = editor(choice)
  if (!tool || ![d.start, d.end, d.swap].every(n => typeof n === 'number' && Number.isSafeInteger(n * 64)) ||
    (choice.plan.kind !== 'bass' && d.swap !== tool.original.swap) || !tool.edit(d)) throw new Error('bounds')
}

function encode(choice: LaneChoice, d: Markers, salt: string, pair: string) {
  return JSON.stringify({ version:1, kind:choice.plan.kind, start:d.start, end:d.end, swap:d.swap, salt, pair })
}

async function identity(binding: PreviewBinding, choice: LaneChoice, signal: AbortSignal, salt: string) {
  if (!binding.address.refs.every(ref => ref.startsWith('local:') && ref.length > 6)) throw new Error('missing')
  const pair = await edition(binding,choice,signal,salt)
  signal.throwIfAborted()
  if (!binding.current()) throw new Error('stale')
  return pair
}

export async function shareRecipe(binding: PreviewBinding, choice: LaneChoice, d: Markers, signal: AbortSignal) {
  const markers = { ...d }
  check(choice, markers)
  const salt = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('')
  return encode(choice,markers,salt,await identity(binding,choice,signal,salt))
}

export async function openRecipe(raw: string, binding: PreviewBinding, choice: LaneChoice, signal: AbortSignal): Promise<Markers> {
  if (raw.length > MAX_CODE) throw new Error('format')
  const text = raw.trim()
  const r = JSON.parse(text)
  if (!r || r.version !== 1 || r.kind !== choice.plan.kind || typeof r.salt !== 'string' ||
    typeof r.pair !== 'string' || !/^[a-f0-9]{32}$/.test(r.salt) || !/^[a-f0-9]{64}$/.test(r.pair)) throw new Error('format')
  const markers = {start:r.start, end:r.end, swap:r.swap}
  // Точный формат исключает лишние и повторяющиеся ключи. Ничего из текста не исполняется.
  if (text !== encode(choice,markers,r.salt,r.pair)) throw new Error('format')
  check(choice,markers)
  if (r.pair !== await identity(binding, choice, signal, r.salt)) throw new Error('pair')
  return markers
}
