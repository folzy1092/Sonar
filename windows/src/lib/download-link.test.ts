import { expect, it } from 'vitest'
import { observeDownloadLink } from './download-link'

it('снимает ограничение после смены сети и прекращает наблюдение при выходе', () => {
  const connection = Object.assign(new EventTarget(), { downlink: 1.5, effectiveType: '4g', saveData: false })
  const seen: boolean[] = []
  const stop = observeDownloadLink({ connection }, value => seen.push(value))
  for (const patch of [{ downlink: 4 }, { effectiveType: '2g' }, { effectiveType: '4g', saveData: true }]) {
    Object.assign(connection, patch)
    connection.dispatchEvent(new Event('change'))
  }
  stop()
  connection.dispatchEvent(new Event('change'))
  expect(seen).toEqual([true, false, true, true])
  observeDownloadLink({}, value => expect(value).toBe(false))()
})
