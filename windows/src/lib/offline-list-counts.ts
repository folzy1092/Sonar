/** One stale or unreadable playlist must not hide other playable lists in offline Library. */
export async function offlineListCounts<T>(
  lists: readonly (readonly [string, () => Promise<{ tracks?: readonly T[] | null }>])[],
  count: (tracks: readonly T[]) => number,
): Promise<Record<string, number>> {
  const results = await Promise.allSettled(lists.map(async ([id, readList]) => {
    const page = await readList()
    return [id, count(page.tracks ?? [])] as const
  }))
  return Object.fromEntries(results.flatMap((r) => r.status === 'fulfilled' ? [r.value] : []))
}
