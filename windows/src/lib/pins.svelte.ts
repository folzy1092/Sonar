// Закрепы в боковой панели (PC_POLISH 2.2в): настройка `tabs.pins` + действия меню. Правила — `app/rail-pins.ts`.
// Пока руками ничего не меняли (`tabs.pins` = null), закрепы — засев в памяти (Любимые + свежие свои), в настройку не
// пишется: иначе засев нового ПК со свежим временем перетёр бы через синк настоящие закрепы на других устройствах.
import { addPin, cleanPins, isPinned, movePin, ownPin, pinKind, seedPins, togglePin, visiblePins, type PinItem } from '../app/rail-pins'
import type { Playlist } from './api'
import { downloads } from './downloads.svelte'
import { library } from './library.svelte'
import { offline } from './offline.svelte'
import { settings } from './settings.svelte'
import { toast } from './toast.svelte'
import { t } from './i18n.svelte'

class Pins {
  /** Всё, что закреплено (и скрытое сейчас), по порядку. */
  get all(): PinItem[] {
    const raw = settings.get('tabs.pins')
    return raw === null ? seedPins(library.playlists) : cleanPins(raw)
  }

  /** Что показать в панели. */
  get shown(): PinItem[] {
    return visiblePins(this.all, { playlists: library.playlists, hasDownloads: downloads.refs.size > 0, offline: offline.on })
  }

  has(ref: string): boolean {
    return isPinned(this.all, ref)
  }

  /** Можно ли это закрепить вообще (меню не показывает пункт для непонятной ссылки). */
  canPin(ref: string): boolean {
    return pinKind(ref) !== null
  }

  private save(next: PinItem[]) {
    settings.set('tabs.pins', next)
  }

  toggle(item: PinItem) {
    if (!pinKind(item.ref)) return
    const was = this.has(item.ref)
    const next = togglePin(this.all, item)
    if (!was && !isPinned(next, item.ref)) {
      toast.show(t('В панели уже слишком много закрепов'))
      return
    }
    this.save(next)
    toast.show(was ? t('Откреплено') : t('Закреплено в панели'))
  }

  /** Свой плейлист: название и обложка — свежие. */
  toggleOwn(p: Playlist) {
    this.toggle(ownPin(p))
  }

  /** Обновить название / обложку уже закреплённого (открыли страницу — данные свежее). */
  refresh(item: PinItem) {
    if (settings.get('tabs.pins') === null || !this.has(item.ref)) return
    const cur = this.all.find((p) => p.ref === item.ref)
    if (!cur || (cur.title === item.title && cur.cover === item.cover)) return
    this.save(addPin(this.all, item))
  }

  /** Перетащили в панели: закреп `fromRef` встаёт на место `toRef`. */
  move(fromRef: string, toRef: string) {
    const all = this.all
    const from = all.findIndex((p) => p.ref === fromRef)
    const to = all.findIndex((p) => p.ref === toRef)
    if (from < 0 || to < 0 || from === to) return
    this.save(movePin(all, from, to))
  }
}

export const pins = new Pins()
