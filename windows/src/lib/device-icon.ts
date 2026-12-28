import type { IconName } from '../components/icons'

/** Значок устройства в списке аккаунта по `platform`; веб-сессия сайта — `browser`, незнакомое значение — телефон. */
export function deviceIcon(platform: string): IconName {
  if (platform === 'windows' || platform === 'macos') return 'monitor'
  if (platform === 'browser') return 'browser'
  return 'phone'
}
