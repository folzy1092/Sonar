import { invoke } from '@tauri-apps/api/core'
import { offline } from './offline.svelte'
import { sonarFailureKey, SONAR_REQUEST_FAILED } from './sonar-connection'

// Never send a provider/account request to the neutral host. The native check owns its fixed
// destination, timeouts, redirect policy, coalescing and short-lived per-origin result.
export async function sonarProbe(forUpdate = false): Promise<string | null> {
  if (offline.on) return 'Нет доступа к сети: включён офлайн-режим'
  try { return await invoke<boolean>('sonar_connection_check', { forUpdate }) ? null : SONAR_REQUEST_FAILED }
  catch (e) { return sonarFailureKey(e) }
}
