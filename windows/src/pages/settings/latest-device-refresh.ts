/** A slow device query (including the native Mac HAL worker) can finish after a
 * later hotplug query or after the Audio panel closed. Publish only the latest
 * generation; invalidate it when the owner screen leaves. */
export function latestDeviceRefresh<T>(load: () => Promise<T>, apply: (result: T) => void) {
  let generation = 0
  return {
    async refresh() {
      const current = ++generation
      try {
        const result = await load()
        if (generation === current) apply(result)
      } catch {
        // Leave the previous device list intact on failure.
      }
    },
    invalidate() { generation++ },
  }
}
