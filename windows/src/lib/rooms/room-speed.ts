import { lang } from '../i18n.svelte'

export function formatRoomSpeed(rate: number): string {
  return rate.toLocaleString(lang(), { minimumFractionDigits: 2, maximumFractionDigits: 2 }) + '×'
}
