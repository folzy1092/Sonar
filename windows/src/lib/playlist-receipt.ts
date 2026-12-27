import { t } from './i18n.svelte'

export function receiptText(text: string, refreshed: boolean | undefined) {
  return refreshed === false ? text + '. ' + t('Не удалось обновить остальные плейлисты.') : text
}
