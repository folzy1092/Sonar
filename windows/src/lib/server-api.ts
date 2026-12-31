// Мост к API сервера для социальной части (друзья, ЛС, комнаты, совместные плейлисты, чарты, «продолжить»):
// одна команда Rust `account_api` с белым списком путей (account.rs `SOCIAL_PREFIXES`), сессия — в keyring.
import { invoke } from '@tauri-apps/api/core'
import { isTauri } from './tauri'
import { observeSonarFailure } from './sonar-route.svelte'
import { t } from './i18n.svelte'

export type Method = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'

export function serverApi<T>(method: Method, path: string, body?: unknown, scopeToken?: string): Promise<T> {
  if (!isTauri) return Promise.reject(new Error(t('Работает только в приложении (npm run tauri dev)')))
  return invoke<T>('account_api', { method, path, body: body ?? null, ...(scopeToken ? { scopeToken } : {}) }).catch(e => { observeSonarFailure(e); throw e })
}

/** Ник в пути — как есть, но закодированный (точка и «_» не меняются). */
export const nick = (u: string) => encodeURIComponent(u.trim().replace(/^@/, '').toLowerCase())
