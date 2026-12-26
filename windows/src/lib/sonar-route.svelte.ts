import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { sonarProbe } from './sonar-probe'
import { SONAR_TRANSPORT } from './sonar-connection'

let evidence = $state<{ origin: string; key: string; at: number } | null>(null)
let active: { origin: string } | null = null
const RETRY_MS = 8000

// Only failed first-party requests trigger a follow-up; the original call returns immediately.
// Never replay a mutation or issue a check for HTTP, auth or music-provider failures.
export function observeSonarFailure(reason: unknown) {
  if (reason !== SONAR_TRANSPORT || offline.on || (typeof navigator !== 'undefined' && navigator.onLine === false)) return
  const origin = account.server
  if (active?.origin === origin || (evidence?.origin === origin && Date.now() - evidence.at < RETRY_MS)) return
  const run = { origin }
  active = run
  void sonarProbe().then(key => {
    if (active === run && account.server === origin && !offline.on) {
      // If health recovered, the original action still failed.
      evidence = { origin, key: key ?? SONAR_TRANSPORT, at: Date.now() }
    }
  }).finally(() => { if (active === run) active = null })
}

export function shownSonarFailure(key: string) {
  return key === SONAR_TRANSPORT && !offline.on && evidence?.origin === account.server && Date.now() - evidence.at < RETRY_MS
    ? evidence.key : key
}
