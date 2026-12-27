// В файле настроек не должно появляться даже адреса локального трека.
// На диске остаются только контрольные суммы и три положения в долях.
import { editor, type LaneChoice, type Marker } from './lanes'

type Markers = Record<Marker, number>
type Bytes = (ref: string, signal: AbortSignal) => Promise<ArrayBuffer>

export interface PreviewAddress {
  owner: string
  context: string | null
  refs: [string, string]
  indices: [number, number]
  // У записей своего плейлиста есть устойчивый ID даже после переноса или удаления соседей.
  occurrences?: readonly [readonly [string, string] | null, readonly [string, string] | null]
  // Идентификаторы живут только в текущей очереди. Их смена отменяет отложенную команду.
  entries: [number, number]
}

export interface PreviewBinding {
  address: PreviewAddress
  read: Bytes
  current: () => boolean
}

async function digest(value: ArrayBuffer | string) {
  const bytes = typeof value === 'string' ? new TextEncoder().encode(value) : value
  const sha = await crypto.subtle.digest('SHA-256', bytes)
  return Array.from(new Uint8Array(sha), b => b.toString(16).padStart(2,'0')).join('')
}

export async function previewKey({owner, context, refs, indices, occurrences}: PreviewAddress) {
  if (!owner || !refs.every(ref => ref.startsWith('local:')) ||
      indices.some(i => !Number.isSafeInteger(i) || i < 0) || indices[0] === indices[1]) throw new Error('pair')
  const slots = indices.map((index, side) => {
    const id = occurrences?.[side]
    return id?.[0] && id[1] ? id : index
  })
  return 'sonar:preview:1:' + await digest(JSON.stringify([owner, context, refs, slots]))
}

export async function edition(binding: PreviewBinding, choice: LaneChoice, signal: AbortSignal, salt?: string) {
  const { address, read } = binding
  const one = async (ref: string) => {
    signal.throwIfAborted()
    if (!binding.current()) throw new Error('stale')
    const bytes = await read(ref,signal).catch(() => { throw new Error('missing') })
    if (!bytes?.byteLength) throw new Error('missing')
    signal.throwIfAborted()
    if (!binding.current()) throw new Error('stale')
    return digest(bytes)
  }
  const [a, b] = address.refs
  const first = await one(a)
  const second = a === b ? first : await one(b)
  const p = choice.plan
  // Привязка к исходному плану. Новое решение Авто нельзя сдвинуть относительно старых точек.
  const value = await digest(JSON.stringify([first, second, choice.bpmA, choice.bpmB,
    p.kind, p.outMs, p.endAMs, p.inMs, p.inAtBar, p.bars, p.tempoA, p.tempoB, p.sync,
    p.beatRatio, p.shift, p.gainDb, p.bassSwapBar, ...(p.vocalPickup ? ['vocalPickup'] : [])]))
  signal.throwIfAborted()
  if (!binding.current()) throw new Error('stale')
  return salt ? digest(JSON.stringify(['sonar-blend-1',salt,value])) : value
}

/** Восстанавливаем только позиции. Кривые, длительности и отступы пересчитывает редактор. */
export async function savedPreview(binding: PreviewBinding, choice: LaneChoice, signal: AbortSignal,
    store: Pick<Storage, 'getItem'|'setItem'>, write?: Markers): Promise<Markers | null> {
  const key = await previewKey(binding.address)
  const old = store.getItem(key)
  if (!write && !old) return null
  const id = await edition(binding, choice, signal)
  signal.throwIfAborted()
  if (!binding.current() || store.getItem(key) !== old) throw new Error('stale')
  const item = write ? { id, ...write } : JSON.parse(old!)
  if (item?.id !== id || ![item.start,item.end,item.swap].every(Number.isFinite)) return null
  const markers = { start:item.start, end:item.end, swap:item.swap }
  if (!editor(choice)?.edit(markers)) return null
  if (write) store.setItem(key,JSON.stringify({id, ...markers}))
  return markers
}
