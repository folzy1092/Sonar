import { invoke } from '@tauri-apps/api/core'
import { isMac } from './desktop-platform'
import { isTauri } from './tauri'
import { t } from './i18n.svelte'

export type NotificationState = 'off' | 'on' | 'denied' | 'unavailable'
export async function macNotificationState(enabled?: boolean): Promise<NotificationState> {
  if (!isMac || !isTauri) return 'unavailable'
  return invoke<NotificationState>('mac_notification_preference', { enabled }).catch(() => 'unavailable')
}

// Системный экран может быть заблокирован. В команду передаётся только вид события, без переписки.
export function macNotify(event: 'message' | 'reaction' | 'release') {
  if (!isMac || !isTauri) return
  const [kind, body] = event === 'message' ? [0, t('Новое сообщение в Sonar')]
    : event === 'reaction' ? [1, t('Новая реакция на трек')] : [2, t('Новинки исполнителей')]
  void invoke('mac_notify', { kind, body }).catch(() => {})
}
