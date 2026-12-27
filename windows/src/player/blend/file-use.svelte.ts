/** Анализ, прослушивание пары и редактор могут одновременно читать один файл. */
const readers = new Map<string, number>()
let active = $state.raw<readonly string[]>([])

export function readingAudio(): readonly string[] {
  return active
}

export async function withAudioFile<T>(ref: string, work: () => Promise<T>): Promise<T> {
  const previous = readers.get(ref) ?? 0
  readers.set(ref, previous + 1)
  if (!previous) active = [...readers.keys()]
  try {
    return await work()
  } finally {
    const left = (readers.get(ref) ?? 1) - 1
    if (left) readers.set(ref, left)
    else {
      readers.delete(ref)
      active = [...readers.keys()]
    }
  }
}
